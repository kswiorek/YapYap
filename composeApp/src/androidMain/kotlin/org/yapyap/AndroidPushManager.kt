package org.yapyap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.unifiedpush.android.connector.FailedReason
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.LocalPushTargetView
import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * Keeps this device's push target (docs/mobile/push-notifications.md) in step with the user's [PushPrefs], the push
 * gateways the network offers, and what FCM and the UnifiedPush distributor gave this app. It reconciles while a node
 * runs: when it reaches Running, when the gateways or the prefs change, when a token or a distributor's answer
 * arrives ([onFcmTokenRefreshed] and the `onUnifiedPush*` calls, from the platform services), and when the settings
 * ask ([recheck], [onDistributorPicked]). One pass at a time, on the latest of these. Publishing is idempotent in the core, so a pass that changes nothing publishes nothing.
 *
 * - **FCM** ([fcm] is null in the foss flavor, which so never reaches Firebase): the gateway the user picked, else
 *   the one the committed target names, else one of the Firebase project this process already runs, else the first.
 *   The project is saved for the next process start ([initOnColdStart]). A project other than the one this process
 *   initialized needs a new process ([AndroidPushStatus.RestartRequired]).
 * - **UnifiedPush**: the distributor the user picked, else the one registered with, else the system's default. Its
 *   wakes go straight from the senders, or through the picked gateway when it offers a VAPID key. A distributor that
 *   answers `VAPID_REQUIRED` is asked once more through a gateway's VAPID key. A registration is sent again only when
 *   what is asked changes, or once per running node while it has no answer, since some distributors may hand out a
 *   new endpoint, and so a new chain event, for every registration.
 * - **Auto** takes FCM when this build and device have Play services and a gateway offers FCM, else UnifiedPush.
 *   Whatever is not used is withdrawn: the FCM token deleted, the distributor unregistered, the target cleared.
 */
class AndroidPushManager(
    private val scope: CoroutineScope,
    private val fcm: FcmBridge?,
    private val unifiedPush: UnifiedPushBridge,
    private val store: PushRegistrationStore,
    private val prefs: Flow<PushPrefs>,
) {
    private val lock = Any()
    private val registration = MutableStateFlow(store.read())

    /** Counts the platform's news, each a reason to reconcile again. */
    private val news = MutableStateFlow(0)

    private val _status = MutableStateFlow<AndroidPushStatus>(AndroidPushStatus.NotRunning)
    val status: StateFlow<AndroidPushStatus> = _status.asStateFlow()

    /** The Firebase project this process initialized, or null while it has none. */
    @Volatile
    private var fcmProject: FcmClientConfig? = null

    /** Set when a node reaches Running; the first UnifiedPush pass then sends an unanswered registration again. */
    private var resendUnanswered = false

    /**
     * Whether the saved Firebase project is another than the one this process initialized, which only a new process
     * switches to (P0). Stays true after the node stops, unlike [AndroidPushStatus.RestartRequired]; the
     * [BackgroundRunner] ends the process once it is idle.
     */
    val restartPending: Boolean
        get() {
            val running = fcmProject ?: return false
            val saved = registration.value.fcmConfig ?: return false
            return saved != running
        }

    /**
     * Initializes Firebase for the saved project, from `Application.onCreate`: an FCM push that started this process is
     * delivered right after it, and Firebase must be up by then (P0). Reads only the small registration file.
     */
    fun initOnColdStart() {
        val config = registration.value.fcmConfig ?: return
        val fcm = fcm ?: return
        runGuarded { initialize(fcm, config) }.onSuccess { fcmProject = config }
    }

    /** Reconciles while each node of [orchestrators] is Running. */
    fun start(orchestrators: StateFlow<Orchestrator?>) {
        scope.launch {
            orchestrators.filterNotNull().collectLatest { orchestrator ->
                orchestrator.state.collectLatest { state ->
                    val runtime = if (state == OrchestratorState.Running) {
                        runGuarded { orchestrator.runtime() }.getOrNull()
                    } else {
                        null
                    }
                    if (runtime == null) {
                        _status.value = AndroidPushStatus.NotRunning
                    } else {
                        reconcileWhileRunning(runtime.push)
                    }
                }
            }
        }
    }

    /** Reconciles [push]'s target until cancelled, when the node leaves Running. */
    suspend fun reconcileWhileRunning(push: PushService) {
        resendUnanswered = true
        combine(push.gateways, prefs, news) { gateways, prefs, _ -> gateways to prefs }
            .conflate()
            .collect { (gateways, prefs) ->
                _status.value = runGuarded { reconcile(push, prefs, gateways) }.getOrDefault(AndroidPushStatus.Failed)
            }
    }

    /** Whether this build reaches FCM at all: the play flavor's does, the foss flavor's never does. */
    val hasFcm: Boolean get() = fcm != null

    /** The UnifiedPush distributors installed now, by package name. */
    fun distributors(): List<String> = unifiedPush.distributors()

    /**
     * Something the platform doesn't report may have changed, while the settings were away from the screen: a
     * distributor installed, or Play services updated. A running node reconciles again.
     */
    fun recheck() {
        news.update { it + 1 }
    }

    /**
     * The user picked [distributor] in the settings. A decline of it, an unregistration from its own screens, is
     * forgotten, so that it is registered with again; the prefs carry the pick itself.
     */
    fun onDistributorPicked(distributor: String) {
        update { if (it.declinedDistributor == distributor) it.copy(declinedDistributor = null) else it }
        news.update { it + 1 }
    }

    /** FCM issued a new token (`onNewToken`); it is read again and published while a node runs. */
    fun onFcmTokenRefreshed() {
        news.update { it + 1 }
    }

    /** The distributor answered the registration with [endpoint]. */
    fun onUnifiedPushEndpoint(endpoint: UnifiedPushEndpoint) {
        update { it.copy(unifiedPush = it.unifiedPush?.copy(endpoint = endpoint, failure = null)) }
        news.update { it + 1 }
    }

    /** The distributor refused the registration. */
    fun onUnifiedPushFailed(failure: FailedReason) {
        update { it.copy(unifiedPush = it.unifiedPush?.copy(failure = failure)) }
        news.update { it + 1 }
    }

    /**
     * The distributor unregistered this app. When it is still installed, the user did it on its screens, so it is not
     * chosen again on its own; one that was uninstalled may be again once it is back.
     */
    fun onUnifiedPushUnregistered() {
        val installed = unifiedPush.distributors()
        update { current ->
            val dropped = current.unifiedPush?.distributor?.takeIf { it in installed }
            current.copy(unifiedPush = null, declinedDistributor = dropped ?: current.declinedDistributor)
        }
        news.update { it + 1 }
    }

    private suspend fun reconcile(
        push: PushService,
        prefs: PushPrefs,
        gateways: List<PushGatewayView>,
    ): AndroidPushStatus = when (prefs.provider) {
        PushProviderChoice.OFF -> withdraw(push, AndroidPushStatus.Off)

        PushProviderChoice.FCM -> {
            val fcm = availableFcm()
            val gateway = fcmGateway(prefs, gateways, push.localTarget.value)
            when {
                fcm == null -> withdraw(push, AndroidPushStatus.Unavailable(PushUnavailable.NO_PLAY_SERVICES))
                gateway == null -> withdraw(push, AndroidPushStatus.Unavailable(PushUnavailable.NO_FCM_GATEWAY))
                else -> throughFcm(push, fcm, gateway)
            }
        }

        PushProviderChoice.UNIFIED_PUSH -> throughUnifiedPush(push, prefs, gateways)

        PushProviderChoice.AUTO -> {
            val fcm = availableFcm()
            val gateway = fcmGateway(prefs, gateways, push.localTarget.value)
            if (fcm != null && gateway != null) {
                throughFcm(push, fcm, gateway)
            } else {
                throughUnifiedPush(push, prefs, gateways)
            }
        }
    }

    /** A UnifiedPush registration is withdrawn only once there is a token to replace it with. */
    private suspend fun throughFcm(push: PushService, fcm: FcmBridge, gateway: PushGatewayView): AndroidPushStatus {
        val config = checkNotNull(gateway.fcm)
        update { it.copy(fcmConfig = config) }
        when (fcmProject) {
            null -> {
                initialize(fcm, config)
                fcmProject = config
            }

            config -> Unit

            else -> return AndroidPushStatus.RestartRequired(gateway.deviceId)
        }
        val token = fcm.token() as? FcmToken.Issued ?: return AndroidPushStatus.Failed
        stopUnifiedPush()
        return published(push.registerFcmTarget(gateway.deviceId, token.value), AndroidPushStatus.Fcm(gateway.deviceId))
    }

    private suspend fun throughUnifiedPush(
        push: PushService,
        prefs: PushPrefs,
        gateways: List<PushGatewayView>,
    ): AndroidPushStatus {
        stopFcm()
        val resend = resendUnanswered.also { resendUnanswered = false }
        val current = registration.value
        val installed = unifiedPush.distributors()
        val distributor = listOfNotNull(
            prefs.unifiedPushDistributor,
            current.unifiedPush?.distributor,
            unifiedPush.defaultDistributor(),
        ).firstOrNull { it in installed && it != current.declinedDistributor }
            ?: return withdraw(push, AndroidPushStatus.Unavailable(PushUnavailable.NO_DISTRIBUTOR))
        val gateway = vapidGateway(distributor, current.unifiedPush, prefs, gateways)
        val asked = current.unifiedPush
        if (asked == null || asked.distributor != distributor || asked.vapidPublicKey != gateway?.vapidPublicKey) {
            return register(UnifiedPushRegistration(distributor, gateway?.vapidPublicKey))
        }
        if (resend && asked.endpoint == null && asked.failure != FailedReason.VAPID_REQUIRED) {
            return register(asked.copy(failure = null))
        }
        asked.failure?.let { return AndroidPushStatus.DistributorRefused(distributor, it) }
        val endpoint = asked.endpoint ?: return AndroidPushStatus.WaitingForDistributor(distributor)
        return published(
            push.registerUnifiedPushTarget(endpoint.url, endpoint.p256dh, endpoint.auth, gateway?.deviceId),
            AndroidPushStatus.UnifiedPush(distributor, gateway?.deviceId),
        )
    }

    private fun register(asked: UnifiedPushRegistration): AndroidPushStatus {
        update { it.copy(unifiedPush = asked) }
        unifiedPush.register(asked.distributor, asked.vapidPublicKey)
        return AndroidPushStatus.WaitingForDistributor(asked.distributor)
    }

    /** Stops every push registration and clears the target; [status] says why. */
    private suspend fun withdraw(push: PushService, status: AndroidPushStatus): AndroidPushStatus {
        stopFcm()
        stopUnifiedPush()
        return published(push.clearPushTarget(), status)
    }

    private suspend fun stopFcm() {
        if (registration.value.fcmConfig == null) return
        // The token the gateway sends to dies with it; a failure (offline) leaves one nothing sends to any more.
        if (fcmProject != null) runGuarded { fcm?.deleteToken() }
        update { it.copy(fcmConfig = null) }
    }

    private fun stopUnifiedPush() {
        if (registration.value.unifiedPush == null) return
        unifiedPush.unregister()
        update { it.copy(unifiedPush = null) }
    }

    private fun availableFcm(): FcmBridge? = fcm?.takeIf { it.isAvailable() }

    private fun initialize(fcm: FcmBridge, config: FcmClientConfig) {
        fcm.initialize(
            FcmBridgeConfig(
                projectId = config.projectId,
                applicationId = config.applicationId,
                apiKey = config.apiKey,
                gcmSenderId = config.gcmSenderId,
            ),
        )
    }

    private fun fcmGateway(
        prefs: PushPrefs,
        gateways: List<PushGatewayView>,
        committed: LocalPushTargetView,
    ): PushGatewayView? {
        val offering = gateways.filter { it.fcm != null }
        val committedGateway = (committed as? LocalPushTargetView.Fcm)?.gatewayDeviceId
        return offering.firstOrNull { it.deviceId.id == prefs.preferredGatewayId }
            ?: offering.firstOrNull { it.deviceId == committedGateway }
            ?: offering.firstOrNull { it.fcm == fcmProject }
            ?: offering.firstOrNull()
    }

    /**
     * The gateway a registration with [distributor] goes through, or null for senders to post to it themselves: the
     * gateway the user picked, else the one [asked] already went through while it still offers that key, else, after
     * a `VAPID_REQUIRED`, the first that offers one.
     */
    private fun vapidGateway(
        distributor: String,
        asked: UnifiedPushRegistration?,
        prefs: PushPrefs,
        gateways: List<PushGatewayView>,
    ): PushGatewayView? {
        val offering = gateways.filter { it.vapidPublicKey != null }
        offering.firstOrNull { it.deviceId.id == prefs.preferredGatewayId }?.let { return it }
        val same = asked?.takeIf { it.distributor == distributor } ?: return null
        return when (val key = same.vapidPublicKey) {
            null -> if (same.failure == FailedReason.VAPID_REQUIRED) offering.firstOrNull() else null
            else -> offering.firstOrNull { it.vapidPublicKey == key }
        }
    }

    private fun published(outcome: Outcome<GlobalEventRefusal>, status: AndroidPushStatus): AndroidPushStatus =
        when (outcome) {
            Outcome.Published -> status
            is Outcome.Refused -> AndroidPushStatus.PublishRefused(outcome.reason)
        }

    /** Changes the registration and stores it; a failed write keeps the change for this process. */
    private fun update(change: (PushRegistration) -> PushRegistration) {
        synchronized(lock) {
            val next = change(registration.value)
            if (next == registration.value) return
            registration.value = next
            runGuarded { store.write(next) }
        }
    }
}
