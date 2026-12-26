package org.yapyap.routing.candidate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Shared candidate core with a Call executor: concurrent fetches run bounded beside the
 * due loop, a running row is not processed again, and WAITING expiry hands the next
 * candidate the turn with the first tried last.
 */
class CandidateCoreTest {

    private val localDevice = PeerId("candidate-local-device-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val holderDevice = PeerId("candidate-holder-device-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val holderAccount = AccountId("candidate-holder-account")
    private val now = epochSeconds(10_000L)

    private class InMemoryAttempts : CandidateLedger<Uuid> {
        private data class Row(
            var attempts: Int = 0,
            var nextAttemptAt: Instant = epochSeconds(0L),
            var waitingDevice: PeerId? = null,
            var waitingUntil: Instant? = null,
            val declined: MutableSet<PeerId> = mutableSetOf(),
        )

        private val rows = mutableMapOf<Uuid, Row>()
        var findDueCalls = 0

        override suspend fun start(id: Uuid, firstAttemptAt: Instant): Boolean {
            if (id in rows) return false
            rows[id] = Row(nextAttemptAt = firstAttemptAt)
            return true
        }

        override suspend fun drop(id: Uuid) {
            rows.remove(id)
        }

        override suspend fun earliestDueAt(): Instant? = rows.values.minOfOrNull { it.nextAttemptAt }

        override suspend fun findDue(now: Instant, limit: Int): List<CandidateEntry<Uuid>> =
            also { findDueCalls++ }.rows.entries.filter { it.value.nextAttemptAt <= now }.take(limit)
                .map { (id, row) -> CandidateEntry(id, row.attempts, row.declined.toSet()) }

        override suspend fun recordAttempt(id: Uuid, nextAttemptAt: Instant) {
            rows[id]?.let { it.attempts += 1; it.nextAttemptAt = nextAttemptAt }
        }

        override suspend fun postpone(id: Uuid, nextAttemptAt: Instant) {
            rows[id]?.nextAttemptAt = nextAttemptAt
        }

        override suspend fun advanceToNow(ids: Collection<Uuid>, now: Instant) {
            ids.forEach { id -> rows[id]?.let { if (it.nextAttemptAt > now) it.nextAttemptAt = now } }
        }

        override suspend fun declinedDevices(id: Uuid): Set<PeerId> = rows[id]?.declined?.toSet().orEmpty()

        override suspend fun addDeclined(id: Uuid, device: PeerId) {
            rows[id]?.declined?.add(device)
        }

        override suspend fun removeDeclined(id: Uuid, devices: Collection<PeerId>) {
            rows[id]?.declined?.removeAll(devices.toSet())
        }

        override suspend fun setWaiting(id: Uuid, device: PeerId, until: Instant) {
            rows[id]?.let { it.waitingDevice = device; it.waitingUntil = until }
        }

        override suspend fun clearWaiting(id: Uuid) {
            rows[id]?.let { it.waitingDevice = null; it.waitingUntil = null }
        }

        fun contains(id: Uuid): Boolean = rows.containsKey(id)

        fun ids(): List<Uuid> = rows.keys.toList()
    }

    private class FakeStrategy(
        val holders: List<PeerId>,
        override val ledger: InMemoryAttempts,
        var wanted: Set<Uuid> = emptySet(),
    ) : CandidateStrategy<Uuid> {
        override suspend fun candidateDevices(id: Uuid): List<PeerId> = holders
        override suspend fun idsWithCandidate(device: PeerId): List<Uuid> =
            if (device in holders) ledger.ids() else emptyList()
        override fun retryDelay(id: Uuid, attempts: Int): Duration = RouterConfig().candidateRetryDelayAfter(attempts)
        override suspend fun isWanted(id: Uuid): Boolean = (id in wanted).also { onWantedAsked(id) }

        /** Runs after each answer of [isWanted], before the core acts on it. */
        var onWantedAsked: suspend (Uuid) -> Unit = {}
    }

    private class FixedPeerPolicy(var nextDevice: PeerId? = null) : SyncPeerPolicy {
        override fun pickNextDevice(
            candidates: List<PeerId>,
            declined: Set<PeerId>,
            unanswered: Set<PeerId>,
        ): PeerId? = nextDevice
    }

    private data class CoreHarness(
        val scope: CoroutineScope,
        val core: CandidateRequestCore<Uuid>,
        val attempts: InMemoryAttempts,
        val strategy: FakeStrategy,
        val policy: FixedPeerPolicy,
        val clock: FakeClock,
        val webRtc: RecordingWebRtcTransport,
    ) {
        private var job: Job? = null

        fun start() {
            job = core.runIn(scope)
        }

        fun stop() {
            job?.cancel()
            scope.cancel()
        }
    }

    private fun coreHarness(
        maxConcurrent: Int = 2,
        holderDevices: List<PeerId> = listOf(holderDevice),
        byLinks: Boolean = false,
        run: suspend (id: Uuid, device: PeerId) -> CallOutcome,
    ): CoreHarness {
        val clock = FakeClock(now)
        val identity = FakeIdentityResolverForRouter(
            localDevice = DeviceIdentity(
                deviceId = localDevice,
                signingKey = SigningPublicKey(byteArrayOf(1)),
                encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
            ),
            peersByAccount = mapOf(holderAccount to holderDevices),
        )
        val routerConfig = RouterConfig()
        val configFlow = MutableStateFlow(routerConfig)
        val tor = RecordingTorTransport()
        val webRtc = RecordingWebRtcTransport()
        holderDevices.forEach(webRtc::simulateEnvelopeChannelOpen)
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = localDevice,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = testTorPeers(identity, tor),
            transportLimits = testTransportLimits(),
            fileLimits = FileLimits(220 * 1024, 220 * 1024, maxSealBytes = 64 * 1024),
            envelopeProtections = PassthroughFakeEnvelopeProtectionService(),
            clock = clock,
            routerConfig = configFlow,
        )
        val linkKeeper = LinkKeeper(
            name = "candidate-test",
            sessions = ctx.torPeers,
            targets = { emptyList() },
            ready = flowOf(false),
            config = MutableStateFlow(routerConfig.torLinkKeeperConfig),
            clock = clock,
        )
        val attempts = InMemoryAttempts()
        val strategy = FakeStrategy(holderDevices, attempts)
        val policy = FixedPeerPolicy(nextDevice = holderDevice)
        val core = CandidateRequestCore(
            ctx = ctx,
            strategy = strategy,
            peerPolicy = if (byLinks) DefaultSyncPeerPolicy(ctx) else policy,
            executor = AttemptExecutor.Call(MutableStateFlow(maxConcurrent), run),
            maxIdlePoll = MutableStateFlow(50.milliseconds),
            linkKeeper = linkKeeper,
        )
        val scope = CoroutineScope(SupervisorJob())
        return CoreHarness(scope, core, attempts, strategy, policy, clock, webRtc)
    }

    @Test
    fun concurrentCalls_bothStartBeforeEitherCompletes() = runBlocking {
        val entered = Channel<Uuid>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val h = coreHarness { id, _ ->
            entered.send(id)
            release.await()
            CallOutcome.Satisfied
        }
        try {
            val first = Uuid.random()
            val second = Uuid.random()
            h.strategy.wanted = setOf(first, second)
            h.core.start(first, now)
            h.core.start(second, now)
            h.start()
            withTimeout(10.seconds) {
                val started = mutableSetOf<Uuid>()
                repeat(2) { started += entered.receive() }
                assertEquals(setOf(first, second), started, "both fetches start before either completes")
            }
            release.complete(Unit)
            withTimeout(10.seconds) {
                while (h.attempts.contains(first) || h.attempts.contains(second)) delay(20.milliseconds)
            }
        } finally {
            h.stop()
        }
    }

    @Test
    fun runningCall_rowIsNotProcessedAgain() = runBlocking {
        var runs = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val h = coreHarness { _, _ ->
            runs += 1
            entered.complete(Unit)
            release.await()
            CallOutcome.Satisfied
        }
        try {
            val id = Uuid.random()
            h.strategy.wanted = setOf(id)
            h.core.start(id, now)
            h.start()
            withTimeout(10.seconds) { entered.await() }
            // Force more due passes past the backoff while the call is still running.
            repeat(3) {
                h.clock.advanceBy(61.seconds)
                h.core.wake()
                delay(200.milliseconds)
            }
            assertEquals(1, runs, "a running row is skipped by the due loop")
            release.complete(Unit)
            withTimeout(10.seconds) {
                while (h.attempts.contains(id)) delay(20.milliseconds)
            }
        } finally {
            h.stop()
        }
    }

    @Test
    fun unanswered_withLinkedUntriedCandidate_retriesImmediatelyNotAfterBackoff() = runBlocking {
        val secondDevice = PeerId("candidate-holder-device2-cccccccccccccccccccccccccccc")
        var runs = 0
        val h = coreHarness(holderDevices = listOf(holderDevice, secondDevice)) { _, _ ->
            runs += 1
            if (runs == 1) CallOutcome.Unanswered else CallOutcome.Satisfied
        }
        try {
            val id = Uuid.random()
            h.strategy.wanted = setOf(id)
            h.core.start(id, now)
            h.start()
            withTimeout(3.seconds) {
                while (runs < 2 || h.attempts.contains(id)) delay(10.milliseconds)
            }
            assertEquals(2, runs, "the untried candidate is asked without waiting out the backoff")
        } finally {
            h.stop()
        }
    }

    @Test
    fun linkUp_ofASilentCandidateWhileAnotherIsAsked_hasItAskedNextWithoutBackoff() = runBlocking {
        val otherDevice = PeerId("candidate-holder-device2-cccccccccccccccccccccccccccc")
        val asked = Channel<PeerId>(Channel.UNLIMITED)
        val releaseOther = CompletableDeferred<Unit>()
        var holderCalls = 0
        val h = coreHarness(holderDevices = listOf(holderDevice, otherDevice), byLinks = true) { _, device ->
            asked.send(device)
            when {
                device == otherDevice -> {
                    releaseOther.await()
                    CallOutcome.NoDirectConnection
                }

                ++holderCalls == 1 -> CallOutcome.Unanswered
                else -> CallOutcome.Satisfied
            }
        }
        try {
            val id = Uuid.random()
            h.strategy.wanted = setOf(id)
            h.core.start(id, now)
            h.start()
            withTimeout(3.seconds) {
                assertEquals(holderDevice, asked.receive())
                assertEquals(otherDevice, asked.receive())
            }
            h.webRtc.simulateEnvelopeChannelClosed(holderDevice)
            delay(100.milliseconds)
            h.webRtc.simulateEnvelopeChannelOpen(holderDevice)
            h.webRtc.setSessionState(WebRtcSessionState(holderDevice, SessionPhase.CONNECTED))
            delay(200.milliseconds)
            releaseOther.complete(Unit)
            withTimeout(3.seconds) { assertEquals(holderDevice, asked.receive()) }
        } finally {
            h.stop()
        }
    }

    @Test
    fun cancel_runningCall_endsIt_andTheIdIsAskedForAnewAtOnce() = runBlocking {
        val entered = Channel<Unit>(Channel.UNLIMITED)
        val h = coreHarness { _, _ ->
            entered.send(Unit)
            awaitCancellation()
        }
        try {
            val id = Uuid.random()
            h.strategy.wanted = setOf(id)
            h.core.start(id, now)
            h.start()
            withTimeout(10.seconds) { entered.receive() }

            h.core.cancel(id)
            assertFalse(h.attempts.contains(id))
            assertTrue(h.core.activity.value.isEmpty())
            h.core.askAnew(id)

            withTimeout(10.seconds) { entered.receive() }
            assertEquals(mapOf(id to AskingState.ASKED), h.core.activity.value)
        } finally {
            h.stop()
        }
    }

    @Test
    fun askAnew_whileTheUnwantedIdIsBeingDropped_keepsIt() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val h = coreHarness { _, _ ->
            asked.complete(Unit)
            awaitCancellation()
        }
        try {
            val id = Uuid.random()
            h.strategy.onWantedAsked = {
                if (h.strategy.wanted.isEmpty()) {
                    h.strategy.wanted = setOf(id)
                    h.core.askAnew(id)
                }
            }
            h.core.start(id, now)
            h.start()

            withTimeout(10.seconds) { asked.await() }
            assertTrue(h.attempts.contains(id))
        } finally {
            h.stop()
        }
    }

    @Test
    fun activity_endsWhenNobodyIsLeftToAsk() = runBlocking {
        val h = coreHarness { _, _ -> CallOutcome.Declined }
        try {
            val id = Uuid.random()
            h.strategy.wanted = setOf(id)
            h.core.start(id, now)
            assertEquals(mapOf(id to AskingState.DUE), h.core.activity.value)
            h.policy.nextDevice = null
            h.start()

            withTimeout(10.seconds) { h.core.activity.first { it.isEmpty() } }
            assertTrue(h.attempts.contains(id), "it rests, it isn't dropped")
        } finally {
            h.stop()
        }
    }

    @Test
    fun start_anIdThatRests_isNoActivity() = runBlocking {
        val h = coreHarness { _, _ -> CallOutcome.Satisfied }
        try {
            val id = Uuid.random()
            h.attempts.start(id, now)

            h.core.start(id, now)

            assertTrue(h.core.activity.value.isEmpty())
        } finally {
            h.stop()
        }
    }

    @Test
    fun idleLoop_sleepsBetweenPasses() = runBlocking {
        val h = coreHarness { _, _ -> CallOutcome.Satisfied }
        try {
            h.start()
            delay(500.milliseconds)
            // maxIdlePoll is 50 ms: about ten passes. A loop that re-wakes itself runs thousands.
            assertTrue(h.attempts.findDueCalls < 50, "idle loop ran ${h.attempts.findDueCalls} passes")
        } finally {
            h.stop()
        }
    }
}
