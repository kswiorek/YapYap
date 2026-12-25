package org.yapyap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How long a failed push registration waits to be tried again: [first], twice as long each time, [longest] at most. */
data class PushRetry(val first: Duration = 30.seconds, val longest: Duration = 15.minutes) {
    fun after(failures: Int): Duration = minOf(first * (1 shl failures.coerceAtMost(MAX_DOUBLINGS)), longest)

    private companion object {
        /** Keeps the shift within an Int. */
        const val MAX_DOUBLINGS = 20
    }
}

/**
 * Keeps this device's push target (docs/modules/mobile/push-notifications.md) in step with the user's [PushPrefs], the push
 * gateways the network offers, and what FCM and the UnifiedPush distributor gave this app. It reconciles while a node
 * runs: when it reaches Running, when the gateways or the prefs change, when a token or a distributor's answer
 * arrives ([onFcmTokenRefreshed] and the `onUnifiedPush*` calls, from the platform services), and when the settings
 * ask ([recheck], [onDistributorPicked]). One pass at a time, on the latest of these. Publishing is idempotent in the
 * core, so a pass that changes nothing publishes nothing. Until the node has read the gateways nothing is touched, and a
 * pass that failed or was refused is tried again after a while ([PushRetry]).
 *
 * - **FCM** ([fcm] is null in the foss flavor, which so never reaches Firebase): the Firebase project the user picked,
 *   else the one this device is registered with, kept while any gateway offers it, else the one most gateways offer.
 *   The project is saved for the next process start ([initOnColdStart]). A project other than the one this process
 *   initialized needs a new process ([AndroidPushStatus.RestartRequired]).
 * - **UnifiedPush**: the distributor the user picked, else the one registered with, else the system's default. One that
 *   wants a VAPID key is not supported. A registration is sent again only when the distributor changes, or once per
 *   running node while it has no answer, since some distributors may hand out a new endpoint, and so a new chain event,
 *   for every registration.
 * - **Auto** takes FCM when this build and device have Play services and a gateway offers a project, else UnifiedPush.
 *   Whatever is not used is withdrawn: the FCM token deleted, the distributor unregistered, the target cleared.
 */
class AndroidPushManager(
    private val scope: CoroutineScope,
    private val fcm: FcmBridge?,
    private val unifiedPush: UnifiedPushBridge,
    private val store: PushRegistrationStore,
    private val prefs: Flow<PushPrefs>,
    private val retry: PushRetry = PushRetry(),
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
     * switches to. Stays true after the node stops, unlike [AndroidPushStatus.RestartRequired]; the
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
     * delivered right after it, and Firebase must be up by then. Reads only the small registration file.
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
    suspend fun reconcileWhileRunning(push: PushService) = coroutineScope {
        val retries = this
        resendUnanswered = true
        var failures = 0
        var nextTry: Job? = null
        combine(push.gateways.filterNotNull(), prefs, news) { gateways, prefs, _ -> gateways to prefs }
            .conflate()
            .collect { (gateways, prefs) ->
                nextTry?.cancel()
                val result = runGuarded { reconcile(push, prefs, gateways) }.getOrDefault(AndroidPushStatus.Failed)
                _status.value = result
                if (result == AndroidPushStatus.Failed || result is AndroidPushStatus.PublishRefused) {
                    val wait = retry.after(failures++)
                    nextTry = retries.launch {
                        delay(wait)
                        news.update { it + 1 }
                    }
                } else {
                    failures = 0
                }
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
            val project = fcmProjectFor(prefs, gateways, push.localTarget.value)
            when {
                fcm == null -> withdraw(push, AndroidPushStatus.Unavailable(PushUnavailable.NO_PLAY_SERVICES))
                project == null -> withdraw(push, AndroidPushStatus.Unavailable(PushUnavailable.NO_FCM_GATEWAY))
                else -> throughFcm(push, fcm, project)
            }
        }

        PushProviderChoice.UNIFIED_PUSH -> throughUnifiedPush(push, prefs)

        PushProviderChoice.AUTO -> {
            val fcm = availableFcm()
            val project = fcmProjectFor(prefs, gateways, push.localTarget.value)
            if (fcm != null && project != null) {
                throughFcm(push, fcm, project)
            } else {
                throughUnifiedPush(push, prefs)
            }
        }
    }

    /** A UnifiedPush registration is withdrawn only once there is a token to replace it with. */
    private suspend fun throughFcm(push: PushService, fcm: FcmBridge, config: FcmClientConfig): AndroidPushStatus {
        update { it.copy(fcmConfig = config) }
        when (fcmProject) {
            null -> {
                initialize(fcm, config)
                fcmProject = config
            }

            config -> Unit

            else -> return AndroidPushStatus.RestartRequired(config.projectId)
        }
        val token = fcm.token() as? FcmToken.Issued ?: return AndroidPushStatus.Failed
        stopUnifiedPush()
        return published(push.registerFcmTarget(config.projectId, token.value), AndroidPushStatus.Fcm(config.projectId))
    }

    private suspend fun throughUnifiedPush(push: PushService, prefs: PushPrefs): AndroidPushStatus {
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
        val asked = current.unifiedPush
        if (asked == null || asked.distributor != distributor) return register(UnifiedPushRegistration(distributor))
        if (resend && asked.endpoint == null && asked.failure != FailedReason.VAPID_REQUIRED) {
            return register(asked.copy(failure = null))
        }
        asked.failure?.let { return AndroidPushStatus.DistributorRefused(distributor, it) }
        val endpoint = asked.endpoint ?: return AndroidPushStatus.WaitingForDistributor(distributor)
        return published(
            push.registerUnifiedPushTarget(endpoint.url, endpoint.p256dh, endpoint.auth),
            AndroidPushStatus.UnifiedPush(distributor),
        )
    }

    private fun register(asked: UnifiedPushRegistration): AndroidPushStatus {
        update { it.copy(unifiedPush = asked) }
        unifiedPush.register(asked.distributor)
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
        // The token the gateways send to dies with it; a failure (offline) leaves one nothing sends to any more.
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

    /**
     * The Firebase project to register with, as one of its gateways describes it. Gateways may describe one project
     * differently (another API key, say); the description in use is kept while one still offers it, so that this alone
     * never asks for a restart.
     */
    private fun fcmProjectFor(
        prefs: PushPrefs,
        gateways: List<PushGatewayView>,
        committed: LocalPushTargetView,
    ): FcmClientConfig? {
        val offered = gateways.map { it.fcm }.groupBy { it.projectId }
        val mostOffered = offered.entries
            .sortedWith(compareByDescending<Map.Entry<String, List<FcmClientConfig>>> { it.value.size }.thenBy { it.key })
            .firstOrNull()?.key
        val projectId = listOfNotNull(
            prefs.preferredProjectId,
            (committed as? LocalPushTargetView.Fcm)?.projectId,
            fcmProject?.projectId,
            mostOffered,
        ).firstOrNull { it in offered } ?: return null
        val descriptions = offered.getValue(projectId)
        return fcmProject?.takeIf { it in descriptions } ?: descriptions.first()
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
