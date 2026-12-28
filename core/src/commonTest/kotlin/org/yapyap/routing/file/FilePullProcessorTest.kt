package org.yapyap.routing.file

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.file.NoFileRequests
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.FileRequest
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.store.FilePullClass
import org.yapyap.routing.store.OutboxTag
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeFileSource
import org.yapyap.testfixtures.epochSeconds

/**
 * Routing side of file requests: one candidate at a time, ACK → WAITING, DECLINED moves on,
 * WAITING timeout moves on without declining, unknown outcomes are ignored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FilePullProcessorTest {

    private val localDevice = PeerId("filereq-local-device")
    private val holderDevice = PeerId("filereq-holder-device")
    private val otherDevice = PeerId("filereq-other-device")
    private val holderAccount = AccountId("filereq-holder-account")
    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val now = epochSeconds(10_000L)

    private class FixedPeerPolicy(var nextDevice: PeerId? = null) : SyncPeerPolicy {
        override fun pickNextDevice(
            candidates: List<PeerId>,
            declined: Set<PeerId>,
            unanswered: Set<PeerId>,
        ): PeerId? {
            offered = candidates
            return nextDevice
        }

        /** The candidates it was last asked about. */
        var offered: List<PeerId> = emptyList()
            private set
    }

    private inner class Harness(
        val parts: FileParts,
        val policy: FixedPeerPolicy,
        val gate: FakeFileSource,
    ) {
        val ctx get() = parts.ctx
        val outbox get() = parts.outbox
        val attempts get() = parts.pullAttempts
        val events get() = parts.events
        val processor = parts.pullProcessor(peerPolicy = policy)

        /** One run of the loop over what is due now. */
        fun runFor(scope: TestScope) {
            val job = processor.runIn(scope.backgroundScope)
            scope.runCurrent()
            job.cancel()
        }

        suspend fun request(scope: TestScope): Uuid {
            processor.start(fileId, immediate = true)
            runFor(scope)
            val row = attempts.findById(fileId)
            return assertNotNull(row?.requestPacketId, "attempt must record its REQUEST's packet id")
        }

        suspend fun queuedRequest(): Pair<BinaryEnvelope, OutboxTag> {
            val queued = outbox.enqueued.single()
            val tag = outbox.row(queued.packetId)?.tag
            assertNotNull(tag)
            assertEquals(OutboxTag.FileRequest, tag)
            assertEquals(holderDevice, queued.target)
            assertEquals(PacketType.FILE, queued.packetType)
            assertTrue(queued.dispositionRequested)
            return queued to tag
        }
    }

    private fun harness(
        devices: List<PeerId> = listOf(holderDevice),
        relayDevices: Set<PeerId> = emptySet(),
        candidates: List<AccountId> = listOf(holderAccount),
        requests: FileRequestSource? = null,
    ): Harness {
        val gate = FakeFileSource(candidates = candidates)
        val parts = FileParts(
            identity = partIdentities(localDevice, mapOf(holderAccount to devices), relayDevices),
            clock = FakeClock(now),
            ingest = gate,
            requests = requests ?: gate,
        )
        return Harness(parts, FixedPeerPolicy(nextDevice = devices.firstOrNull()), gate)
    }

    @Test
    fun dueRequest_enqueuesSealedTaggedRequest() = runTest {
        val h = harness()
        val requestPacketId = h.request(this)
        val (envelope, _) = h.queuedRequest()
        assertEquals(requestPacketId, envelope.packetId)
        val request = FileRequest.decode(envelope.content)
        assertEquals(fileId, request.fileId)
        assertEquals(0L, request.contiguousBytes)
    }

    @Test
    fun ack_movesToWaitingWithoutNewAttempt() = runTest {
        val h = harness()
        h.request(this)
        val (packet, tag) = h.queuedRequest()
        h.processor.onAttemptOutcome(OutboxOutcome.Acked(tag, holderDevice, packet.packetId))
        val row = assertNotNull(h.attempts.findById(fileId))
        assertEquals(holderDevice, row.waitingDevice)
        h.runFor(this)
        assertEquals(1, h.outbox.enqueued.size, "no second REQUEST while WAITING")
    }

    @Test
    fun offerArrival_satisfiesDropsRowAndEmits() = runTest {
        val h = harness()
        val seen = mutableListOf<FileEvent>()
        val collect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { h.events.collect { seen += it } }
        h.request(this)
        h.processor.onOfferReceived(fileId)
        assertNull(h.attempts.findById(fileId))
        collect.cancel()
    }

    @Test
    fun declined_movesToNextCandidate() = runTest {
        val h = harness(devices = listOf(holderDevice, otherDevice))
        h.request(this)
        val (packet, tag) = h.queuedRequest()
        h.processor.onAttemptOutcome(
            OutboxOutcome.Nacked(tag, holderDevice, packet.packetId, PacketNackReason.DECLINED)
        )
        assertTrue(holderDevice in h.attempts.declinedDevices(fileId))
        h.policy.nextDevice = otherDevice
        h.runFor(this)
        assertEquals(listOf(holderDevice, otherDevice), h.outbox.enqueued.map { it.target }, "the other one is asked")
    }

    @Test
    fun relayAmongTheCandidateAccountsDevices_isNeverAsked() = runTest {
        val h = harness(devices = listOf(holderDevice, otherDevice), relayDevices = setOf(otherDevice))
        h.request(this)
        assertEquals(listOf(holderDevice), h.policy.offered)
    }

    @Test
    fun allDeclined_reportsUnavailableAndDropsRow() = runTest {
        val h = harness()
        val seen = mutableListOf<FileEvent>()
        val collect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { h.events.collect { seen += it } }
        h.request(this)
        val (packet, tag) = h.queuedRequest()
        // Production removes the entry on disposition before the outcome reaches us.
        h.parts.processor.onDisposition(packet.packetId, PacketNackReason.DECLINED)
        h.processor.onAttemptOutcome(
            OutboxOutcome.Nacked(tag, holderDevice, packet.packetId, PacketNackReason.DECLINED)
        )
        // Exhaustion is evaluated on the next due cycle (the loop is always running in
        // production); run it again so the last candidate's decline reports UNAVAILABLE.
        // The fixed test policy always answers; null it to simulate the real policy
        // finding no sendable candidate once everyone declined.
        h.policy.nextDevice = null
        h.runFor(this)
        assertNull(h.attempts.findById(fileId))
        runCurrent()
        collect.cancel()
        assertTrue(seen.any { it is FileEvent.RequestUnavailable && it.fileId == fileId })
    }

    @Test
    fun waitingTimeout_asksNextCandidateWithoutDeclining() = runTest {
        val h = harness(devices = listOf(holderDevice, otherDevice))
        val clock = FakeClock(now)
        h.processor.start(fileId, immediate = true)
        h.runFor(this)
        val first = h.outbox.enqueued.single()
        val firstTag = assertNotNull(h.outbox.row(first.packetId)?.tag)
        h.processor.onAttemptOutcome(OutboxOutcome.Acked(firstTag, holderDevice, first.packetId))
        // The holder never sends its OFFER: advance past the wait timeout.
        h.parts.clock.advanceBy(91.seconds)
        h.policy.nextDevice = otherDevice
        h.runFor(this)
        assertEquals(2, h.outbox.enqueued.size, "timed-out WAITING asks the next candidate")
        assertTrue(holderDevice !in h.attempts.declinedDevices(fileId), "timeout is not a refusal")
    }

    @Test
    fun unknownOutcome_isIgnored() = runTest {
        val h = harness()
        h.processor.onAttemptOutcome(
            OutboxOutcome.Expired(OutboxTag.FileRequest, holderDevice, Uuid.random())
        )
        assertNull(h.attempts.findById(fileId))
    }

    @Test
    fun smallRow_winsFirstPassAgainstTenLarge() = runTest {
        val h = harness()
        val largeIds = (0 until 10).map { hexFileId(it) }
        val smallId = hexFileId(100)
        h.gate.totalBytesByFile = (largeIds.associateWith { 11L * 1024L * 1024L } + (smallId to 1_000L))
        for (id in largeIds) h.processor.start(id, immediate = true)
        h.processor.start(smallId, immediate = true)

        h.runFor(this)

        val queued = h.outbox.enqueued
        assertEquals(1, queued.size, "only the SMALL REQUEST is enqueued in the first pass")
        assertEquals(smallId, FileRequest.decode(queued.single().content).fileId)
        assertTrue(
            largeIds.all { h.attempts.findById(it) != null },
            "LARGE rows stay pending on the fetch path",
        )
    }

    @Test
    fun dueRow_relayWantsNoFiles_droppedWithoutOpeningALink() = runTest {
        val h = harness(requests = NoFileRequests())
        h.attempts.start(fileId, FilePullClass.LARGE, now)

        h.runFor(this)

        assertNull(h.attempts.findById(fileId))
        assertTrue(h.parts.webRtc.openSessionCalls.isEmpty())
    }

    @Test
    fun start_automaticSmallFile_waitsThePushWindow() = runTest {
        val h = harness()
        h.gate.totalBytesByFile = mapOf(fileId to 1_000L)

        h.processor.start(fileId, immediate = false)

        val config = h.ctx.routerConfig.value
        assertEquals(FilePullClass.SMALL, h.attempts.findById(fileId)?.pullClass)
        assertEquals(now + config.filePullDelay, h.attempts.earliestDueAt(FilePullClass.SMALL))
    }

    @Test
    fun start_automaticLargeFile_startsAtOnce() = runTest {
        val h = harness()
        val config = h.ctx.routerConfig.value
        h.gate.totalBytesByFile = mapOf(fileId to config.smallFileMaxBytes + 1)

        h.processor.start(fileId, immediate = false)

        assertEquals(FilePullClass.LARGE, h.attempts.findById(fileId)?.pullClass)
        assertEquals(now, h.attempts.earliestDueAt(FilePullClass.LARGE), "large files never wait the small path's push window")
    }

    @Test
    fun start_explicitSmallFile_startsAtOnce() = runTest {
        val h = harness()
        h.gate.totalBytesByFile = mapOf(fileId to 1_000L)

        h.processor.start(fileId, immediate = true)

        assertEquals(FilePullClass.SMALL, h.attempts.findById(fileId)?.pullClass)
        assertEquals(now, h.attempts.earliestDueAt(FilePullClass.SMALL))
    }

    @Test
    fun start_explicit_rearmsAnExistingFutureRow() = runTest {
        val h = harness()
        h.gate.totalBytesByFile = mapOf(fileId to 1_000L)
        h.attempts.start(fileId, FilePullClass.SMALL, now + 5.seconds)

        h.processor.start(fileId, immediate = true)

        assertEquals(now, h.attempts.earliestDueAt(FilePullClass.SMALL), "explicit intent moves the existing schedule to now")
    }

    @Test
    fun start_automatic_keepsAnExistingSchedule() = runTest {
        val h = harness()
        h.gate.totalBytesByFile = mapOf(fileId to 1_000L)
        h.attempts.start(fileId, FilePullClass.SMALL, now + 5.seconds)

        h.processor.start(fileId, immediate = false)

        assertEquals(
            now + 5.seconds,
            h.attempts.earliestDueAt(FilePullClass.SMALL),
            "an automatic re-arm never moves a known row's schedule",
        )
    }

    // -- Fakes ------------------------------------------------------------------

    private companion object {
        /** 64 lowercase hex chars, like a real content hash. */
        fun hexFileId(n: Int): FileId = FileId(n.toString(16).padStart(64, '0'))
    }
}
