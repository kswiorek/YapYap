package org.yapyap.orchestrator.onboarding

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.crypto.store.BootstrapProgress
import org.yapyap.crypto.store.BootstrapSessionStore
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.identity.ProvisionalIdentitySeeder
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.Intro
import org.yapyap.routing.router.BootstrapCarrier
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Newcomer onboarding handshake: consumes authenticated [Intro]s, seeds the sponsor's
 * provisional rows, triggers the global-room range sync; the secret burns at COMPLETE
 * (still projector-owned — SYNCING is terminal until the fold reports our own Add event).
 *
 * Sole writer of the session slot ([BootstrapSessionStore]): all entry points funnel through
 * [beginSession] or the boot resume, so the timer is armed on every path. Dormant unless a
 * session exists. Every transition is logged (the headless onboarding UX, next to the
 * [OnboardingState] flow on the orchestrator).
 */
internal class DefaultOnboardingProvider(
    private val bootstrapCarrier: BootstrapCarrier,
    private val sessionStore: BootstrapSessionStore,
    private val syncCoordinator: SyncCoordinator,
    private val identityReader: IdentityReader,
    private val provisionalSeeder: ProvisionalIdentitySeeder,
    private val projector: GlobalEventProjector,
    private val clock: Clock = Clock.System,
    private val config: StateFlow<OrchestratorConfig>,
) : OnboardingProvider {

    private val _state = MutableStateFlow(OnboardingState.IDLE)
    override val state: StateFlow<OnboardingState> = _state.asStateFlow()

    private var collectJob: Job? = null
    private var deliveryJob: Job? = null

    /** The device our recovery request went to, while waiting for its delivery confirmation. */
    @Volatile
    private var awaitedRequest: PeerId? = null
    private var identityChangesJob: Job? = null
    private var timeoutJob: Job? = null
    private var scope: CoroutineScope? = null

    override fun start(scope: CoroutineScope) {
        this.scope = scope
        // Dormant unless resuming: no collector without a persisted session. Intros can't pass
        // the AEAD gate session-less, so nothing is lost; beginSession activates.
        scope.launch {
            if (sessionStore.session() == null) return@launch
            // Only a session left by a previous run is resumed. A session begun in this
            // process (beginSession can run before this coroutine does) is already live;
            // "resuming" it could take its state back to an earlier step.
            if (_state.value != OnboardingState.IDLE) return@launch
            activate()
            resumeInterruptedOnboarding()
        }
    }

    /** Launch the intro collector (idempotent); [beginSession] calls this on the fresh-setup path. */
    private fun activate() {
        val owner = scope ?: return
        if (collectJob?.isActive == true) return
        // Subscribe before any intro can arrive; on a restart mid-onboarding an intro could
        // race this boot.
        collectJob = owner.launch {
            bootstrapCarrier.bootstrapPackets.collect { event ->
                val intro = event.payload as? Intro ?: return@collect
                onBootstrapIntro(intro)
            }
        }
        // The projector's fold reports our own Add event (SYNCING → COMPLETE) — subscribed once
        // alongside the intro collector; dormant until the fold commits our device.
        if (identityChangesJob?.isActive != true) {
            identityChangesJob = owner.launch {
                projector.stateChanges.collect { change -> onIdentityStateChange(change) }
            }
        }
    }

    override suspend fun stop() {
        timeoutJob?.cancel()
        timeoutJob = null
        deliveryJob?.cancel()
        deliveryJob = null
        collectJob?.cancel()
        collectJob = null
        identityChangesJob?.cancel()
        identityChangesJob = null
        scope = null
    }

    override suspend fun beginSession(secret: ByteArray) {
        checkNotNull(scope) { "OnboardingProvider must be started before beginning a session" }
        val deadline = clock.now() + config.value.onboardingSessionLifetime
        sessionStore.setActiveSecret(secret, deadline)
        activate()
        transitionTo(
            OnboardingState.AWAITING_INTRO,
            "Onboarding session begun; waiting for sponsor intro",
            fields = mapOf("deadline" to deadline),
        )
        armTimeout(deadline)
    }

    override suspend fun awaitRequestDelivery(target: PeerId) {
        if (scope == null) return
        if (_state.value == OnboardingState.AWAITING_INTRO) {
            transitionTo(
                OnboardingState.REQUEST_SENT,
                "Recovery request sent; waiting for delivery",
                fields = mapOf("target" to target),
            )
        }
        listenForDelivery(target)
        // The intro or the ACK may have come first; their progress stays.
        sessionStore.update { session ->
            if (session.progress != BootstrapProgress.AwaitingIntro) return@update session
            session.copy(progress = BootstrapProgress.RequestSent(target))
        }
    }

    private fun listenForDelivery(target: PeerId) {
        val owner = scope ?: return
        awaitedRequest = target
        if (deliveryJob?.isActive == true) return
        deliveryJob = owner.launch {
            bootstrapCarrier.deliveries.collect { delivery ->
                val delivered = delivery.target
                if (delivered != awaitedRequest) return@collect
                awaitedRequest = null
                val current = _state.value
                if (current != OnboardingState.REQUEST_SENT && current != OnboardingState.AWAITING_INTRO) return@collect
                transitionTo(
                    OnboardingState.REQUEST_DELIVERED,
                    "Recovery request delivered; waiting for the intro",
                    fields = mapOf("target" to delivered),
                )
                sessionStore.update { session ->
                    if (session.progress == BootstrapProgress.Syncing) return@update session
                    session.copy(progress = BootstrapProgress.RequestDelivered)
                }
            }
        }
    }

    override suspend fun cancelOnboarding() {
        awaitedRequest = null
        timeoutJob?.cancel()
        timeoutJob = null
        sessionStore.burn()
        transitionTo(OnboardingState.IDLE, "onboarding session cleared; secret burned")
    }

    /** Single choke point for state changes — every transition is logged for headless operators. */
    private fun transitionTo(state: OnboardingState, message: String, fields: Map<String, Any?> = emptyMap()) {
        _state.value = state
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.SESSION_STATE_CHANGED,
            message = message,
            fields = mapOf("onboardingState" to state) + fields,
        )
    }

    /**
     * A persisted session means a restart interrupted onboarding: go on from the step it had reached,
     * unless the deadline passed (burn + TIMED_OUT) or the fold already anchors us
     * (burn + COMPLETE).
     */
    private suspend fun resumeInterruptedOnboarding() {
        val session = sessionStore.session() ?: return
        if (clock.now() >= session.deadline) {
            sessionStore.burn()
            transitionTo(
                OnboardingState.TIMED_OUT,
                "Onboarding session expired while down; secret burned",
                fields = mapOf("deadline" to session.deadline),
            )
        } else if (isLocalDeviceAnchoredInGlobalChain()) {
            sessionStore.burn()
            transitionTo(
                OnboardingState.COMPLETE,
                "Local device already anchored in the global chain; secret burned",
            )
        } else {
            val progress = session.progress
            val resumed = when (progress) {
                BootstrapProgress.AwaitingIntro -> OnboardingState.AWAITING_INTRO
                is BootstrapProgress.RequestSent -> OnboardingState.REQUEST_SENT
                BootstrapProgress.RequestDelivered -> OnboardingState.REQUEST_DELIVERED
                BootstrapProgress.Syncing -> OnboardingState.SYNCING
            }
            transitionTo(resumed, "Resumed interrupted onboarding", fields = mapOf("deadline" to session.deadline))
            // The request itself is still in the outbox, which goes on sending it.
            if (progress is BootstrapProgress.RequestSent) listenForDelivery(progress.target)
            armTimeout(session.deadline)
        }
    }

    /**
     * Anchored once the projector's commit clears our device row's provisional bit — i.e. the
     * fold carries our own Add event. Until the projector exists every local row stays
     * provisional, so this reads false (same as the old hardcoded stub).
     */
    private suspend fun isLocalDeviceAnchoredInGlobalChain(): Boolean {
        val localDeviceId = identityReader.getLocalDeviceIdentity()?.deviceId ?: return false
        return !identityReader.isDeviceProvisional(localDeviceId)
    }

    /** Arm the in-memory expiry against the persisted deadline (re-armed on every transition). */
    private fun armTimeout(deadline: Instant) {
        val owner = scope ?: return
        timeoutJob?.cancel()
        timeoutJob = owner.launch {
            val remaining = deadline - clock.now()
            if (remaining > Duration.ZERO) delay(remaining)
            onTimeout()
        }
    }

    /** Burn the secret and surface TIMED_OUT once the persisted deadline passes. */
    private suspend fun onTimeout() {
        val current = _state.value
        if (!current.inProgress) return
        val session = sessionStore.session() ?: return
        if (clock.now() < session.deadline) {
            // Stale timer (deadline was extended after this arm); re-arm against the new instant.
            armTimeout(session.deadline)
            return
        }
        sessionStore.burn()
        transitionTo(
            OnboardingState.TIMED_OUT,
            "Onboarding timed out waiting for intro/sync; secret burned",
            fields = mapOf("waitingIn" to current, "deadline" to session.deadline),
        )
    }

    private suspend fun onBootstrapIntro(intro: Intro) {
        // The sync phase gets its own budget — extend first, then do the fallible work.
        val syncDeadline = clock.now() + config.value.onboardingSessionLifetime
        sessionStore.update { it.copy(deadline = syncDeadline, progress = BootstrapProgress.Syncing) }
        transitionTo(
            OnboardingState.SYNCING,
            "Sponsor intro received; seeding provisional rows and syncing global room",
            fields = mapOf(
                "sponsorDeviceId" to intro.device.deviceId,
                "sponsorAccountId" to intro.account.accountId,
                "dagHeadTips" to intro.dagHeadTipIds,
                "deadline" to syncDeadline,
            ),
        )
        armTimeout(syncDeadline)
        // FK order: account, device, membership. Never clobber existing rows with intro data
        // (the role stays projector-owned; both seeds are insert-only).
        provisionalSeeder.seedProvisionalPeerAccount(
            identity = intro.account,
            role = AccountRole.MEMBER,
            displayName = intro.account.displayName,
        )
        provisionalSeeder.seedProvisionalPeerDevice(
            accountId = intro.account.accountId,
            deviceType = intro.deviceType,
            identity = intro.device,
            torEndpoint = intro.torEndpoint,
        )
        projector.seedProvisionalMember(intro.account.accountId)
        // Before the first global event arrives: this device never elects its network.
        projector.pinGenesis(intro.genesis)
        syncCoordinator.requestFrontierSync(RoomId.GLOBAL, intro.dagHeadTipIds, atOnce = true)
        // SYNCING is terminal until the fold reports our own Add event: the projector's
        // stateChanges collector (see activate) drives COMPLETE + burn via onIdentityStateChange
        // once our device is committed; the timeout above is the backstop.
    }

    /**
     * The fold committed our own AddDevice — the local device is anchored in the global chain:
     * burn the one-time secret and surface COMPLETE. Ignored unless mid-onboarding and for our
     * own device (other devices' commits are projector business, not ours).
     */
    private suspend fun onIdentityStateChange(change: IdentityStateChange) {
        if (change !is IdentityStateChange.DeviceAdded) return
        val current = _state.value
        if (!current.inProgress) return
        val localDeviceId = identityReader.getLocalDeviceIdentity()?.deviceId ?: return
        if (change.deviceId != localDeviceId) return
        timeoutJob?.cancel()
        timeoutJob = null
        sessionStore.burn()
        transitionTo(
            OnboardingState.COMPLETE,
            "Local device anchored in the global chain; secret burned",
            fields = mapOf("accountId" to change.accountId, "deviceId" to change.deviceId),
        )
    }
}
