@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.file

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.file.port.FileEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/**
 * Orchestrator side: the pull trigger, re-requestable vs refused states, and accounting through [FileEvent]s.
 */
class FilePullCoordinatorTest {
    private val world = FileWorld()

    @AfterTest
    fun closeWorld() = world.close()

    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val senderAccount = AccountId("coordinator-sender")
    private val mediaOwner = AccountId("media-owner")
    private val smallImage = FileId("1".repeat(64))
    private val hugeImage = FileId("2".repeat(64))
    private val textFile = FileId("3".repeat(64))
    private val svgImage = FileId("4".repeat(64))

    private val timeSource = TestTimeSource()
    private val receiveEvents = MutableSharedFlow<FileReceiveEvent>(extraBufferCapacity = 16)
    private val pending get() = world.stores.pendingFilePulls
    private val receives get() = world.stores.fileReceives

    private suspend fun TestScope.coordinator(
        mediaChanges: Flow<Unit> = emptyFlow(),
        mediaMaxBytes: Long = Long.MAX_VALUE,
    ) = world.pullCoordinator(
        world.startEngine(this),
        events = receiveEvents,
        mediaChanges = mediaChanges,
        mediaMaxBytes = mediaMaxBytes,
        timeSource = timeSource,
    )

    private fun message(
        attachment: MessageAttachment = MessageAttachment(fileId, "img.jpg", "image/jpeg", 1_000L),
    ): DagPayload.Text = world.chat.text(senderAccount, attachments = listOf(attachment))

    private suspend fun seedReceive(
        status: FileReceiveStatus,
        totalBytes: Long = 1_000L,
        contiguousBytes: Long = 100L,
        hashMismatches: Int = 0,
        at: Instant = world.clock.now(),
    ) = receives.upsert(
        world.receiveRow(
            world.unhashedManifest(fileId, totalBytes), status, contiguousBytes, hashMismatches, at,
        ),
    )

    private suspend fun hotMedia(
        fileId: FileId,
        mimeType: String = "image/png",
        totalBytes: Long = 100L,
        key: String = "avatar",
        scope: RoomId = RoomId.GLOBAL,
    ) {
        val subject = MetadataSubject.Account(mediaOwner)
        val entries = world.stores.metadata.mediaOf(subject, scope)
        world.stores.metadata.replace(
            subject, scope, emptyList(),
            entries + StoredMediaRef(subject, scope, key, MediaRef(fileId, mimeType, totalBytes, null)),
        )
    }

    @Test
    fun messageIngest_withAttachment_opensPendingAndStartsRequest() = runTest {
        val coordinator = coordinator()

        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.ingest(message())
        advanceTimeBy(1.seconds)
        runCurrent()

        val pending = pending.find(fileId)
        assertNotNull(pending, "trigger opens a pending row")
        assertEquals(PendingFilePullStatus.PENDING, pending.status)
        assertEquals(1, world.carrier.started.size)
        assertEquals(fileId, world.carrier.started.single().first)
        assertEquals(false, world.carrier.started.single().second, "automatic trigger: routing waits the push window")
        coordinator.stop()
    }

    @Test
    fun readyFile_doesNotTrigger() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.READY, contiguousBytes = 1_000L)
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.ingest(message())
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(pending.find(fileId))
        assertTrue(world.carrier.started.isEmpty())
        coordinator.stop()
    }

    @Test
    fun largeAttachment_belowAutoDownload_triggersRequest() = runTest {
        val coordinator = coordinator()
        val payload = message(MessageAttachment(fileId, "big.bin", null, 100L * 1024 * 1024))
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.ingest(payload)
        advanceTimeBy(1.seconds)
        runCurrent()
        // The orchestrator only decides to ask; routing pins the class and starts a large file
        // at once without waiting the small path's push window.
        assertNotNull(pending.find(fileId))
        assertEquals(1, world.carrier.started.size)
        assertEquals(fileId, world.carrier.started.single().first)
        assertEquals(false, world.carrier.started.single().second, "automatic trigger: routing decides by class")
        coordinator.stop()
    }

    @Test
    fun largeAttachment_aboveAutoDownload_leavesNoRowAndNoRequest() = runTest {
        val coordinator = coordinator()
        val payload = message(MessageAttachment(fileId, "huge.bin", "application/octet-stream", 300L * 1024 * 1024))
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.ingest(payload)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(pending.find(fileId), "no pull until the user downloads")
        assertTrue(world.carrier.started.isEmpty())
        // Above the limit nothing is stored: no DECLINED row is made up from the attachment.
        assertNull(receives.find(fileId))
        coordinator.stop()
    }

    @Test
    fun smallAttachment_aboveAutoDownload_waitsForUserAccept() = runTest {
        world.config.value = OrchestratorConfig(autoDownloadMaxBytes = 0L)
        val coordinator = coordinator()
        coordinator.start(this)
        runCurrent()
        world.ingest(message())
        runCurrent()
        // The gate is about the user's attention, not the router's small/large boundary:
        // even a small file above it waits for the user's download.
        assertNull(pending.find(fileId), "no pull until the user downloads")
        assertTrue(world.carrier.started.isEmpty())
        assertNull(receives.find(fileId), "no row is written before an OFFER or a click")
        coordinator.stop()
    }

    @Test
    fun satisfiedAndReady_dropPending() = runTest {
        val coordinator = coordinator()
        pending.upsertPending(fileId, world.clock.now())
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.carrier.events.emit(FileEvent.RequestSatisfied(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(pending.find(fileId))

        pending.upsertPending(fileId, world.clock.now())
        receiveEvents.emit(FileReceiveEvent.Ready(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(pending.find(fileId))
        coordinator.stop()
    }

    @Test
    fun unavailableMarked_declinedTerminalUntilRearmed() = runTest {
        val coordinator = coordinator()
        pending.upsertPending(fileId, world.clock.now())
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.carrier.events.emit(FileEvent.RequestUnavailable(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(PendingFilePullStatus.UNAVAILABLE, pending.find(fileId)?.status)

        // A new message referencing the file re-arms the trigger.
        world.ingest(message())
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(PendingFilePullStatus.PENDING, pending.find(fileId)?.status)
        assertTrue(world.carrier.started.isNotEmpty())
        coordinator.stop()
    }

    @Test
    fun noDirectConnection_keepsPending() = runTest {
        val coordinator = coordinator()
        pending.upsertPending(fileId, world.clock.now())
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.carrier.events.emit(FileEvent.NoDirectConnection(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNotNull(pending.find(fileId), "online-but-unconnectable stays pending for a later candidate")
        coordinator.stop()
    }

    @Test
    fun largeGapTrigger_abortsFetchAndStalls() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.IN_FLIGHT, totalBytes = 100L * 1024 * 1024, at = world.clock.now() - 601.seconds)
        coordinator.start(this)
        runCurrent()
        timeSource += 11.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.STALLED, receives.find(fileId)?.status)
        assertEquals(listOf(fileId), world.carrier.aborted)
        assertNotNull(pending.find(fileId), "stalled large receive re-opens the request")
        coordinator.stop()
    }

    @Test
    fun gapTrigger_stalledPrefixReopensRequestWithoutCancelling() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.IN_FLIGHT, at = world.clock.now() - 11.minutes)
        coordinator.start(this)
        runCurrent()
        timeSource += 11.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        val row = assertNotNull(pending.find(fileId), "stalled prefix re-opens the request")
        assertEquals(PendingFilePullStatus.PENDING, row.status)
        assertTrue(world.carrier.started.any { it.first == fileId })
        val receive = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.STALLED, receive.status)
        assertEquals(100L, receive.contiguousBytes, "P is kept: the gap trigger cancels nothing")
        coordinator.stop()
    }

    @Test
    fun gapTrigger_progressingPrefixDoesNotStall() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.IN_FLIGHT)
        coordinator.start(this)
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(fileId)?.status)
        assertNull(pending.find(fileId), "a progressing receive is left alone")
        coordinator.stop()
    }

    @Test
    fun stalledReceive_reopensRequestOnSweep() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.STALLED, hashMismatches = 1)
        coordinator.start(this)
        runCurrent()
        // The startup sweep runs before the periodic delay, so the stalled request re-opens at once.
        assertNotNull(pending.find(fileId), "the startup sweep re-opens the stalled request")
        assertTrue(world.carrier.started.isNotEmpty())
        advanceTimeBy(61.seconds)
        runCurrent()
        assertNotNull(pending.find(fileId), "the periodic sweep keeps the request open")
        coordinator.stop()
    }

    @Test
    fun stalledPendingReceive_laterSweeps_reArmWithoutResettingTheSchedule() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.STALLED, hashMismatches = 1)
        pending.upsertPending(fileId, world.clock.now())
        coordinator.start(this)
        repeat(3) {
            advanceTimeBy(61.seconds)
            runCurrent()
        }
        assertTrue(world.carrier.started.isNotEmpty())
        assertTrue(
            world.carrier.started.none { (_, immediate) -> immediate },
            "an already-pending stalled file never moves routing's schedule to now",
        )
        coordinator.stop()
    }

    @Test
    fun stalledReceive_whoseRequestRanOutOfHolders_isNotReArmedBySweeps() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.STALLED, hashMismatches = 1)
        // Every holder declined: UNAVAILABLE is terminal until a new message or the user re-opens.
        pending.upsertPending(fileId, world.clock.now())
        pending.setUnavailable(fileId, world.clock.now())
        coordinator.start(this)
        repeat(3) {
            advanceTimeBy(61.seconds)
            runCurrent()
        }
        assertEquals(PendingFilePullStatus.UNAVAILABLE, pending.find(fileId)?.status)
        assertTrue(world.carrier.started.isEmpty(), "no request re-armed every sweep")
        coordinator.stop()
    }

    @Test
    fun freshStall_reArmsARequestThatHadRunOutOfHolders() = runTest {
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.IN_FLIGHT)
        pending.upsertPending(fileId, world.clock.now())
        pending.setUnavailable(fileId, world.clock.now())
        coordinator.start(this)
        runCurrent()
        // The transfer that was delivering goes silent past the stall timeout.
        timeSource += 11.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.STALLED, receives.find(fileId)?.status)
        assertEquals(PendingFilePullStatus.PENDING, pending.find(fileId)?.status, "a fresh stall asks again")
        assertTrue(world.carrier.started.isNotEmpty())
        coordinator.stop()
    }

    @Test
    fun offerAcceptedAfterStart_thatNeverSendsAByte_stalls() = runTest {
        val coordinator = coordinator()
        coordinator.start(this)
        runCurrent()
        // An OFFER accepted while running: IN_FLIGHT, and no chunk (so no Progress) ever arrives.
        seedReceive(FileReceiveStatus.IN_FLIGHT, contiguousBytes = 0L)
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(fileId)?.status, "its gap window starts now")
        timeSource += 11.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.STALLED, receives.find(fileId)?.status)
        assertNotNull(pending.find(fileId), "the stalled file is requested again")
        coordinator.stop()
    }

    @Test
    fun restartAfterLongSleep_doesNotFireGapTriggerAtOnce() = runTest {
        // A receive idle for longer than the stall timeout, then a restart: the fresh
        // marks on start mean the gap trigger waits a full timeout instead of firing at once.
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.IN_FLIGHT, at = world.clock.now() - 11.minutes)
        coordinator.start(this)
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(fileId)?.status)
        assertNull(pending.find(fileId))
        // Even advancing the monotonic clock by only half the timeout still leaves it alone.
        timeSource += 5.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(fileId)?.status)
        coordinator.stop()
    }

    @Test
    fun slowPushPastGrace_getsNoRequest() = runTest {
        // A push progressing past the small-file grace period (60s) emits Progress, which
        // drops the pending row: no REQUEST goes out while bytes arrive.
        val coordinator = coordinator()
        seedReceive(FileReceiveStatus.IN_FLIGHT, totalBytes = 10_000L, contiguousBytes = 0L)
        pending.upsertPending(fileId, world.clock.now())
        coordinator.start(this)
        runCurrent()
        // Progress arrives before the grace period ends.
        receiveEvents.emit(FileReceiveEvent.Progress(fileId, 100L, 10_000L))
        advanceTimeBy(61.seconds)
        runCurrent()
        assertNull(pending.find(fileId), "progressing push covers the grace period")
        assertTrue(world.carrier.started.isEmpty(), "no REQUEST while a push progresses")
        coordinator.stop()
    }

    @Test
    fun noSpace_isEndedAndNotReRequested() = runTest {
        val coordinator = coordinator()
        // Simulate a NO_SPACE row (as the engine records on a full volume).
        seedReceive(FileReceiveStatus.NO_SPACE, contiguousBytes = 0L)
        coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        world.ingest(message())
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(pending.find(fileId), "NO_SPACE is refused, never auto-resurrected")
        assertTrue(world.carrier.started.isEmpty())
        coordinator.stop()
    }

    @Test
    fun start_hotImageWithinLimit_pullsIt() = runTest {
        hotMedia(smallImage)
        val coordinator = coordinator(mediaMaxBytes = 1_000L)

        coordinator.start(this)
        runCurrent()

        assertEquals(
            setOf(smallImage to false),
            world.carrier.started.toSet(),
            "the start sweep may re-arm the same row",
        )
        coordinator.stop()
    }

    @Test
    fun start_oversizeOrNonRasterHotRef_isNotPulled() = runTest {
        hotMedia(hugeImage, totalBytes = 5_000L)
        hotMedia(textFile, mimeType = "text/plain", key = "bg")
        hotMedia(svgImage, mimeType = "image/svg+xml", key = "icon")
        val coordinator = coordinator(mediaMaxBytes = 1_000L)

        coordinator.start(this)
        runCurrent()

        assertTrue(world.carrier.started.isEmpty())
        coordinator.stop()
    }

    @Test
    fun start_hotRefInScopeTheLocalAccountIsNotActiveIn_isNotPulled() = runTest {
        val foreign = world.chat.addRoom()
        val own = world.chat.addRoom()
        val left = world.chat.addRoom()
        world.chat.join(room = own)
        world.chat.join(room = left, mask = 0, status = RoomMemberStatus.REMOVED)
        hotMedia(hugeImage, scope = foreign)
        hotMedia(smallImage, scope = own)
        hotMedia(textFile, scope = left)
        val coordinator = coordinator(mediaMaxBytes = 1_000L)

        coordinator.start(this)
        runCurrent()

        assertEquals(setOf(smallImage), world.carrier.started.map { it.first }.toSet())
        coordinator.stop()
    }

    @Test
    fun mediaChanges_emission_pullsNewHotMedia() = runTest {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val coordinator = coordinator(mediaChanges = changes, mediaMaxBytes = 1_000L)
        coordinator.start(this)
        runCurrent()
        assertTrue(world.carrier.started.isEmpty())

        hotMedia(smallImage)
        changes.emit(Unit)
        runCurrent()

        assertEquals(
            setOf(smallImage to false),
            world.carrier.started.toSet(),
            "the start sweep may re-arm the same row",
        )
        coordinator.stop()
    }
}
