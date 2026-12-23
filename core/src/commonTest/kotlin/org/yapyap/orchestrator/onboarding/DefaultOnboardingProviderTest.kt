package org.yapyap.orchestrator.onboarding

import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.store.BootstrapSessionStore
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.identity.IdentityStore
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.routing.router.BootstrapAck
import org.yapyap.routing.router.BootstrapPacketEvent
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.NoopBootstrapCarrier
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

private class FakeOnboardingRouter(
    packets: Flow<BootstrapPacketEvent>,
    deliveries: Flow<BootstrapAck> = emptyFlow(),
) {
    val bootstrap = object : NoopBootstrapCarrier() {
        override val bootstrapPackets: Flow<BootstrapPacketEvent> = packets
        override val deliveries: Flow<BootstrapAck> = deliveries
    }
}

private class NoopSyncCoordinator : SyncCoordinator {
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun requestFrontierSync(
        roomId: RoomId,
        tips: List<MessageId>,
        senderAccount: AccountId?,
        candidates: Set<AccountId>,
    ) = Unit

    override suspend fun refreshCandidatesFor(roomId: RoomId) = Unit
}

private class NoopGlobalEventProjector : GlobalEventProjector {
    override val stateChanges: Flow<IdentityStateChange> = emptyFlow()
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) = Unit

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) = Unit
    override suspend fun publishOwnAccountDevice(invite: Invite) = Unit
    override suspend fun publishRelayedDevice(request: RecoveryRequest) = Unit
    override suspend fun publishGrantAdmin(targetAccountId: AccountId) = Unit
    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) = Unit
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) = Unit
    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) = Unit
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = Unit
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = Unit
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) = Unit
    override suspend fun publishSetPushTarget(target: PushTarget?) = Unit
    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) = Unit
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = emptyList()
    override suspend fun seedProvisionalMember(accountId: AccountId) = Unit
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DefaultOnboardingProviderTest {

    private val start = epochSeconds(10_000L)

    private fun providerUnderTest(
        clock: FakeClock,
        sessionStore: BootstrapSessionStore,
        packets: MutableSharedFlow<BootstrapPacketEvent> = MutableSharedFlow(extraBufferCapacity = 64),
        config: OrchestratorConfig = OrchestratorConfig(),
        identityKeyRepository: IdentityStore = InMemoryIdentityStore(),
        deliveries: MutableSharedFlow<BootstrapAck> = MutableSharedFlow(extraBufferCapacity = 16),
    ): DefaultOnboardingProvider {
        val router = FakeOnboardingRouter(packets, deliveries)
        return DefaultOnboardingProvider(
            bootstrapCarrier = router.bootstrap,
            sessionStore = sessionStore,
            syncCoordinator = NoopSyncCoordinator(),
            identityReader = identityKeyRepository,
            provisionalSeeder = identityKeyRepository,
            projector = NoopGlobalEventProjector(),
            clock = clock,
            config = MutableStateFlow(config),
        )
    }

    @Test
    fun start_noSession_staysIdle() = runTest {
        val provider = providerUnderTest(FakeClock(start), BootstrapSessionStore(InMemoryKeyStore()))

        provider.start(this)
        runCurrent()

        assertEquals(OnboardingState.IDLE, provider.state.value)
        provider.stop()
    }

    @Test
    fun start_liveSession_resumesAwaitingIntro_thenTimesOutAndBurns() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        val window = 5.minutes
        sessionStore.setActiveSecret(ByteArray(32) { 1 }, start + window)
        val provider = providerUnderTest(clock, sessionStore)

        provider.start(this)
        // runCurrent, not advanceUntilIdle: the latter fast-forwards through the armed delay,
        // and the stale-timer re-arm (gated on the separately-advanced FakeClock) would
        // reschedule forever under virtual time.
        runCurrent()
        assertEquals(OnboardingState.AWAITING_INTRO, provider.state.value)

        // Still inside the window: nothing happens. Both clocks advance together.
        clock.advanceBy(window - 1.minutes)
        advanceTimeBy((window - 1.minutes).inWholeMilliseconds)
        runCurrent()
        assertEquals(OnboardingState.AWAITING_INTRO, provider.state.value)

        // Past the deadline: burn + TIMED_OUT.
        clock.advanceBy(2.minutes)
        advanceTimeBy(2.minutes.inWholeMilliseconds)
        runCurrent()
        assertEquals(OnboardingState.TIMED_OUT, provider.state.value)
        assertNull(sessionStore.session())
        provider.stop()
    }

    @Test
    fun start_expiredSession_timesOutImmediately() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        sessionStore.setActiveSecret(ByteArray(32) { 1 }, start - 1.minutes)
        val provider = providerUnderTest(clock, sessionStore)

        provider.start(this)
        runCurrent()

        assertEquals(OnboardingState.TIMED_OUT, provider.state.value)
        assertNull(sessionStore.session())
        provider.stop()
    }

    @Test
    fun cancelOnboarding_burnsAndIdles_andTimerNeverFires() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        sessionStore.setActiveSecret(ByteArray(32) { 1 }, start + 5.minutes)
        val provider = providerUnderTest(clock, sessionStore)

        provider.start(this)
        runCurrent()
        assertEquals(OnboardingState.AWAITING_INTRO, provider.state.value)

        provider.cancelOnboarding()
        assertEquals(OnboardingState.IDLE, provider.state.value)

        clock.advanceBy(10.minutes)
        advanceTimeBy(10.minutes.inWholeMilliseconds)
        runCurrent()
        assertEquals(OnboardingState.IDLE, provider.state.value)
        provider.stop()
    }

    @Test
    fun recoveryRequest_sentThenDelivered_onlyByItsTarget() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        val deliveries = MutableSharedFlow<BootstrapAck>(extraBufferCapacity = 16)
        val provider = providerUnderTest(clock, sessionStore, deliveries = deliveries)
        provider.start(this)
        provider.beginSession(ByteArray(32) { 1 })
        val target = PeerId("recovery-responder")

        provider.awaitRequestDelivery(target)
        runCurrent()
        assertEquals(OnboardingState.REQUEST_SENT, provider.state.value)

        deliveries.emit(BootstrapAck(PeerId("someone-else"), account = null))
        runCurrent()
        assertEquals(OnboardingState.REQUEST_SENT, provider.state.value, "another device's ACK changes nothing")

        deliveries.emit(BootstrapAck(target, account = null))
        runCurrent()
        assertEquals(OnboardingState.REQUEST_DELIVERED, provider.state.value)
        provider.stop()
    }

    @Test
    fun requestStates_stillTimeOut() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        val config = OrchestratorConfig()
        val provider = providerUnderTest(clock, sessionStore, config = config)
        provider.start(this)
        provider.beginSession(ByteArray(32) { 1 })
        provider.awaitRequestDelivery(PeerId("recovery-responder"))
        runCurrent()

        clock.advanceBy(config.onboardingSessionLifetime + 1.minutes)
        advanceTimeBy((config.onboardingSessionLifetime + 1.minutes).inWholeMilliseconds)
        runCurrent()
        assertEquals(OnboardingState.TIMED_OUT, provider.state.value)
        provider.stop()
    }

    @Test
    fun cancel_afterDelivery_ignoresALateDelivery() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        val deliveries = MutableSharedFlow<BootstrapAck>(extraBufferCapacity = 16)
        val provider = providerUnderTest(clock, sessionStore, deliveries = deliveries)
        provider.start(this)
        provider.beginSession(ByteArray(32) { 1 })
        val target = PeerId("recovery-responder")
        provider.awaitRequestDelivery(target)
        runCurrent()

        provider.cancelOnboarding()
        deliveries.emit(BootstrapAck(target, account = null))
        runCurrent()
        assertEquals(OnboardingState.IDLE, provider.state.value)
        provider.stop()
    }
}
