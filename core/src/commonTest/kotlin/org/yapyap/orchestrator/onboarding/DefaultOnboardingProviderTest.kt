package org.yapyap.orchestrator.onboarding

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
import org.yapyap.orchestrator.identity.IdentityStore
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.GenesisHash
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.Intro
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.BootstrapAck
import org.yapyap.routing.router.BootstrapPacketEvent
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.NoopBootstrapCarrier
import org.yapyap.testfixtures.NoopGlobalEventProjector
import org.yapyap.testfixtures.RecordingSyncCoordinator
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

class DefaultOnboardingProviderTest {

    private val start = epochSeconds(10_000L)

    private fun providerUnderTest(
        clock: FakeClock,
        sessionStore: BootstrapSessionStore,
        packets: MutableSharedFlow<BootstrapPacketEvent> = MutableSharedFlow(extraBufferCapacity = 64),
        config: OrchestratorConfig = OrchestratorConfig(),
        identityKeyRepository: IdentityStore = InMemoryIdentityStore(),
        deliveries: MutableSharedFlow<BootstrapAck> = MutableSharedFlow(extraBufferCapacity = 16),
        projector: NoopGlobalEventProjector = NoopGlobalEventProjector(),
    ): DefaultOnboardingProvider {
        val router = FakeOnboardingRouter(packets, deliveries)
        return DefaultOnboardingProvider(
            bootstrapCarrier = router.bootstrap,
            sessionStore = sessionStore,
            syncCoordinator = RecordingSyncCoordinator(),
            identityReader = identityKeyRepository,
            provisionalSeeder = identityKeyRepository,
            projector = projector,
            clock = clock,
            config = MutableStateFlow(config),
        )
    }

    private fun introEvent() = BootstrapPacketEvent(
        Intro(
            account = AccountIdentity(AccountId("sponsor-account"), displayName = "Sponsor", signingKey = null),
            device = DeviceIdentity(
                deviceId = PeerId("sponsor-device"),
                signingKey = SigningPublicKey(byteArrayOf(3)),
                encryptionKey = EncryptionPublicKey(byteArrayOf(4)),
            ),
            deviceType = DeviceType.DESKTOP,
            torEndpoint = TorEndpoint("sponsor.onion", 80),
            dagHeadTipIds = emptyList(),
            genesis = GenesisHash(ByteArray(32) { 7 }),
        ),
        receivedAt = start,
    )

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
        assertNull(sessionStore.session(), "the session secret is burned")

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
    fun intro_pinsTheNetworkItNames() = runTest {
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        sessionStore.setActiveSecret(ByteArray(32) { 1 }, start + 5.minutes)
        val packets = MutableSharedFlow<BootstrapPacketEvent>(extraBufferCapacity = 64)
        val pinned = mutableListOf<GenesisHash>()
        val projector = object : NoopGlobalEventProjector() {
            override suspend fun pinGenesis(genesis: GenesisHash) {
                pinned += genesis
            }
        }
        val provider = providerUnderTest(FakeClock(start), sessionStore, packets, projector = projector)
        provider.start(this)
        runCurrent()

        packets.emit(introEvent())
        runCurrent()

        assertEquals(listOf(GenesisHash(ByteArray(32) { 7 })), pinned)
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

    @Test
    fun restart_whileRequestIsSent_goesOnWaitingForItsDelivery() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        val target = PeerId("recovery-responder")
        val before = providerUnderTest(clock, sessionStore)
        before.start(this)
        before.beginSession(ByteArray(32) { 1 })
        before.awaitRequestDelivery(target)
        before.stop()

        val deliveries = MutableSharedFlow<BootstrapAck>(extraBufferCapacity = 16)
        val after = providerUnderTest(clock, sessionStore, deliveries = deliveries)
        after.start(this)
        runCurrent()
        assertEquals(OnboardingState.REQUEST_SENT, after.state.value)

        deliveries.emit(BootstrapAck(PeerId("someone-else"), account = null))
        runCurrent()
        assertEquals(OnboardingState.REQUEST_SENT, after.state.value, "another device's ACK changes nothing")

        deliveries.emit(BootstrapAck(target, account = null))
        runCurrent()
        assertEquals(OnboardingState.REQUEST_DELIVERED, after.state.value)
        after.stop()

        val later = providerUnderTest(clock, sessionStore)
        later.start(this)
        runCurrent()
        assertEquals(OnboardingState.REQUEST_DELIVERED, later.state.value)
        later.stop()
    }

    @Test
    fun restart_whileSyncing_goesOnSyncing_withTheSyncDeadline() = runTest {
        val clock = FakeClock(start)
        val sessionStore = BootstrapSessionStore(InMemoryKeyStore())
        val config = OrchestratorConfig()
        val packets = MutableSharedFlow<BootstrapPacketEvent>(extraBufferCapacity = 64)
        val before = providerUnderTest(clock, sessionStore, packets = packets)
        before.start(this)
        before.beginSession(ByteArray(32) { 1 })
        runCurrent()
        clock.advanceBy(5.minutes)
        packets.emit(introEvent())
        runCurrent()
        assertEquals(OnboardingState.SYNCING, before.state.value)
        before.stop()

        val after = providerUnderTest(clock, sessionStore)
        after.start(this)
        runCurrent()
        assertEquals(OnboardingState.SYNCING, after.state.value)
        assertEquals(start + 5.minutes + config.onboardingSessionLifetime, sessionStore.session()?.deadline)
        after.stop()
    }
}
