@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.file

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.FileCancelReason
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.file.port.FileRefusalReason
import org.yapyap.testfixtures.TestFiles
import org.yapyap.testfixtures.importHeld
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Step 4 gates (orchestrator-cleanup.md §3): admission follows the pull row, the user's download,
 * cancel and delete, and the recovery of a delete that crashed mid-way.
 */
class FileDeleteAndAdmissionTest {
    private val world = FileWorld()

    @AfterTest
    fun closeWorld() = world.close()

    private val descriptors get() = world.stores.fileDescriptors
    private val receives get() = world.stores.fileReceives
    private val pulls get() = world.stores.pendingFilePulls

    private class Device(val engine: ReceiveEngine, val coordinator: DefaultFilePullCoordinator)

    private suspend fun TestScope.device(): Device {
        val engine = world.startEngine(this)
        return Device(engine, world.pullCoordinator(engine))
    }

    // -- Admission -------------------------------------------------------------

    @Test
    fun offerWithoutPullRow_isRefused_thenTheIngestPullLetsItIn() = runTest {
        val device = device()
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")

        val refused = device.engine.checkOffer(manifest)
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(refused).reason,
            "an OFFER with no receive and no pull row is unwanted",
        )
        assertNull(receives.find(manifest.fileId), "the refused OFFER writes nothing")

        device.coordinator.start(this)
        runCurrent()
        world.ingest(messageWith(manifest))
        advanceTimeBy(1.seconds)
        runCurrent()

        val pull = assertNotNull(pulls.find(manifest.fileId), "the small attachment's ingest asks")
        assertEquals(PendingFilePullStatus.PENDING, pull.status)
        assertEquals(listOf(manifest.fileId to false), world.carrier.started, "the automatic pull waits the push window")
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(manifest))
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(manifest.fileId)?.status)
        device.coordinator.stop()
    }

    @Test
    fun offerForHotMedia_isRefusedUntilTheMediaPullOpensItsRow() = runTest {
        val device = device()
        val manifest = manifestOf()
        val owner = AccountId("media-owner")
        val subject = MetadataSubject.Account(owner)
        world.stores.metadata.replace(
            subject, RoomId.GLOBAL, emptyList(),
            listOf(
                StoredMediaRef(
                    subject, RoomId.GLOBAL, "avatar",
                    MediaRef(manifest.fileId, "image/png", manifest.totalBytes, null),
                ),
            ),
        )

        assertIs<FileOfferVerdict.Refuse>(device.engine.checkOffer(manifest), "a pushed OFFER with no pull row is unwanted")

        device.coordinator.start(this)
        runCurrent()

        assertEquals(PendingFilePullStatus.PENDING, pulls.find(manifest.fileId)?.status)
        assertEquals(setOf(manifest.fileId to false), world.carrier.started.toSet())
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(manifest))
        device.coordinator.stop()
    }

    @Test
    fun offerAboveAutoDownload_isRefused_untilDownloadFileCreatesThePullRow() = runTest {
        world.config.value = OrchestratorConfig(autoDownloadMaxBytes = 1024L)
        val device = device()
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")

        device.coordinator.start(this)
        runCurrent()
        world.ingest(messageWith(manifest))
        advanceTimeBy(1.seconds)
        runCurrent()

        assertNull(pulls.find(manifest.fileId), "above the limit nothing is asked before the click")
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(device.engine.checkOffer(manifest)).reason,
        )
        assertNull(receives.find(manifest.fileId), "the bypass must not leave a receive row")

        device.coordinator.downloadFile(manifest.fileId)

        assertEquals(PendingFilePullStatus.PENDING, pulls.find(manifest.fileId)?.status)
        assertEquals(listOf(manifest.fileId to true), world.carrier.started, "the click asks at once")
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(manifest))
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(manifest.fileId)?.status)
        device.coordinator.stop()
    }

    @Test
    fun cancelDownload_makesALateRelayCopyRefused() = runTest {
        val device = device()
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")
        pulls.upsertPending(manifest.fileId, world.clock.now())
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(manifest))
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(manifest.fileId)?.status)

        device.coordinator.cancelDownload(manifest.fileId)

        assertEquals(listOf(manifest.fileId), world.carrier.aborted)
        assertNull(pulls.find(manifest.fileId), "the pull row drops")
        assertEquals(FileReceiveStatus.DECLINED, receives.find(manifest.fileId)?.status)
        assertNull(world.files.fileSize(part(manifest.fileId)), "the .part is dropped")
        // A relay copy still in flight after the decline: the fetch path sees an ended receive.
        assertIs<FileAppendResult.Ended>(device.engine.append(manifest.fileId, 0, bytes))
        // A fresh OFFER does not resurrect a DECLINED receive either.
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(device.engine.checkOffer(manifest)).reason,
        )
    }

    // -- Delete ----------------------------------------------------------------

    @Test
    fun deleteFile_refusesOffers_thenDownloadFileRemovesTheMarkerAndLetsItIn() = runTest {
        val device = device()
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")
        val held = importFile("gate.bin", bytes)

        device.coordinator.deleteFile(held.manifest.fileId)

        val marker = assertNotNull(descriptors.findById(held.manifest.fileId), "the delete leaves a marker")
        assertEquals(FileDescriptorStatus.DELETED, marker.status)
        assertFalse(world.files.exists((held.source as FileSource.LocalPath).path), "the copy's bytes go")
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(device.engine.checkOffer(manifest)).reason,
            "a deleted file is never mistaken for a missing one",
        )

        device.coordinator.downloadFile(held.manifest.fileId)

        assertNull(descriptors.findById(held.manifest.fileId), "downloadFile removes the DELETED marker")
        assertEquals(PendingFilePullStatus.PENDING, pulls.find(held.manifest.fileId)?.status)
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(manifest))
    }

    @Test
    fun deleteFile_copyRemovesItsBytes_referenceKeepsTheOriginal() = runTest {
        val device = device()
        val copy = importFile("copy.bin", world.bytes(4096))
        val copyPath = (copy.source as FileSource.LocalPath).path

        device.coordinator.deleteFile(copy.manifest.fileId)

        assertEquals(FileDescriptorStatus.DELETED, descriptors.findById(copy.manifest.fileId)?.status)
        assertFalse(world.files.exists(copyPath), "a COPY loses its bytes on delete")

        val referenceSource = world.source("mine.bin", world.bytes(4096, seed = 1))
        val reference =
            world.store.importHeld(FileSource.LocalPath(referenceSource), "mine.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, reference.storage)

        device.coordinator.deleteFile(reference.manifest.fileId)

        assertEquals(FileDescriptorStatus.DELETED, descriptors.findById(reference.manifest.fileId)?.status)
        assertTrue(world.files.exists(referenceSource), "a REFERENCE's original is never deleted")
    }

    @Test
    fun deleteFile_answersTheTransferAuthorsWithDeclined() = runTest {
        val device = device()
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")
        val held = importFile("cancel.bin", bytes)
        assertEquals(held.manifest.fileId, manifest.fileId)
        // The same file is arriving: a live receive row, its `.part` and a staged chunk must go too.
        world.stageReceive(manifest)
        pulls.upsertPending(manifest.fileId, world.clock.now())

        device.coordinator.deleteFile(held.manifest.fileId)

        assertEquals(listOf(held.manifest.fileId), world.carrier.aborted, "a live large pull is aborted")
        val expectedEnds: List<Pair<FileId, FileReceiveEnd>> =
            listOf(held.manifest.fileId to FileReceiveEnd.Cancelled(FileCancelReason.DECLINED))
        assertEquals(expectedEnds, world.carrier.ends, "the senders free their transfers")
        assertNull(pulls.find(held.manifest.fileId), "the pull row drops")
        assertNull(receives.find(held.manifest.fileId), "the live receive row drops")
        assertTrue(receives.stagedRefsByFile(held.manifest.fileId).isEmpty(), "its staged rows drop")
        assertNull(world.files.fileSize(part(manifest.fileId)), "and its .part")
    }

    @Test
    fun deleteFile_whenTheCopyBytesDeletionFails_stillDropsTheReceiveAndKeepsTheMarker() = runTest {
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")
        val copyPath = Path(world.storeDir, manifest.fileId.value)
        // Only the store copy fails to delete; the engine's `.part` cleanup still works.
        world.files.onDelete = { if (it == copyPath) throw IOException("disk failed") }
        val device = device()
        val held = importFile("stuck.bin", bytes)
        assertEquals(manifest.fileId, held.manifest.fileId)
        assertEquals(copyPath, (held.source as FileSource.LocalPath).path)
        world.stageReceive(manifest)

        device.coordinator.deleteFile(held.manifest.fileId)

        assertEquals(
            FileDescriptorStatus.DELETED,
            descriptors.findById(held.manifest.fileId)?.status,
            "the marker is written before the bytes, so a disk error cannot leave it HELD",
        )
        assertTrue(world.files.exists(copyPath), "the failed deletion leaves the bytes for the startup repair")
        assertEquals(listOf(held.manifest.fileId), world.carrier.aborted, "the transfer is still aborted")
        val expectedEnds: List<Pair<FileId, FileReceiveEnd>> =
            listOf(held.manifest.fileId to FileReceiveEnd.Cancelled(FileCancelReason.DECLINED))
        assertEquals(expectedEnds, world.carrier.ends, "the authors are still answered")
        assertNull(receives.find(held.manifest.fileId), "the receive row is still dropped")
        assertTrue(receives.stagedRefsByFile(held.manifest.fileId).isEmpty(), "and its staged rows")
        assertNull(world.files.fileSize(part(manifest.fileId)), "and its .part")
    }

    @Test
    fun deleteFile_withoutDescriptor_isANoop() = runTest {
        val device = device()
        val unknown = FileId("ab".repeat(32))

        device.coordinator.deleteFile(unknown)

        assertNull(descriptors.findById(unknown))
        assertNull(receives.find(unknown))
        assertNull(pulls.find(unknown))
        assertTrue(world.carrier.aborted.isEmpty(), "nothing was being transferred")
        assertTrue(world.carrier.ends.isEmpty(), "no author is answered for a file we never held")
    }

    @Test
    fun recover_repairsADeletedDescriptorWithLeftoverReceiveAndPart() = runTest {
        val bytes = world.bytes(4096)
        val manifest = world.manifestFor(bytes, "gate.bin")
        val storePath = Path(world.storeDir, manifest.fileId.value)
        world.files.createDirectories(world.storeDir)
        world.files.createDirectories(world.incomingDir)
        TestFiles.write(storePath, bytes)
        // The crash left the copy's bytes, a receive row, its .part and a staged chunk behind.
        descriptors.upsert(
            world.descriptor(manifest, FileDescriptorStatus.DELETED, FileSource.LocalPath(storePath)),
        )
        world.stageReceive(manifest)

        // A restart's engine repairs it before ingest accepts calls.
        world.startEngine(this)

        assertNull(receives.find(manifest.fileId), "the leftover receive row is dropped")
        assertTrue(receives.stagedRefsByFile(manifest.fileId).isEmpty(), "staged rows are dropped")
        assertNull(
            world.files.fileSize(part(manifest.fileId)),
            "the .part is dropped",
        )
        assertNull(world.files.fileSize(storePath), "the store retries the copy-bytes deletion")
        assertEquals(FileDescriptorStatus.DELETED, descriptors.findById(manifest.fileId)?.status)
    }

    // -- Point 15 and the undo --------------------------------------------------

    @Test
    fun downloadFile_onAnInFlightOrStalledReceive_isANoop() = runTest {
        val device = device()
        val inFlight = manifestOf(seed = 2)
        val stalled = manifestOf(seed = 3)
        receives.upsert(world.receiveRow(inFlight, FileReceiveStatus.IN_FLIGHT))
        receives.upsert(world.receiveRow(stalled, FileReceiveStatus.STALLED))

        device.coordinator.downloadFile(inFlight.fileId)
        device.coordinator.downloadFile(stalled.fileId)

        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(inFlight.fileId)?.status, "in-flight is left alone")
        assertEquals(FileReceiveStatus.STALLED, receives.find(stalled.fileId)?.status, "a stall re-asks by itself")
        assertNull(pulls.find(inFlight.fileId))
        assertNull(pulls.find(stalled.fileId))
        assertTrue(world.carrier.started.isEmpty(), "no pull restarts for a file already arriving")
    }

    @Test
    fun downloadFile_clearsDeclinedNoSpaceAndFailedReceives() = runTest {
        val device = device()
        val declined = manifestOf(seed = 4)
        val noSpace = manifestOf(seed = 6)
        val failed = manifestOf(seed = 5)
        receives.upsert(world.receiveRow(declined, FileReceiveStatus.DECLINED))
        receives.upsert(world.receiveRow(noSpace, FileReceiveStatus.NO_SPACE))
        receives.upsert(world.receiveRow(failed, FileReceiveStatus.FAILED))

        device.coordinator.downloadFile(declined.fileId)
        device.coordinator.downloadFile(noSpace.fileId)
        device.coordinator.downloadFile(failed.fileId)

        assertNull(receives.find(declined.fileId), "a DECLINED row is cleared")
        assertNull(receives.find(noSpace.fileId), "a NO_SPACE row is cleared")
        assertNull(receives.find(failed.fileId), "a FAILED row is cleared")
        for (ended in listOf(declined, noSpace, failed)) {
            assertEquals(PendingFilePullStatus.PENDING, pulls.find(ended.fileId)?.status)
        }
        assertEquals(
            listOf(declined.fileId to true, noSpace.fileId to true, failed.fileId to true),
            world.carrier.started,
            "every download asks at once",
        )
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(declined))
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(noSpace))
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(failed))
    }

    // -- checkOffer's state table ----------------------------------------------

    @Test
    fun checkOffer_deletedBeforeHeld_activeContinues_endedRefused() = runTest {
        val device = device()
        val total = 4096L

        // DELETED is checked first and refused, even with a READY receive row still around.
        val deleted = world.manifestFor(world.bytes(total.toInt(), seed = 6))
        descriptors.upsert(world.descriptor(deleted, FileDescriptorStatus.DELETED))
        receives.upsert(world.receiveRow(deleted, FileReceiveStatus.READY))
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(device.engine.checkOffer(deleted)).reason,
        )

        // HELD answers AlreadyReady.
        val held = world.manifestFor(world.bytes(total.toInt(), seed = 7))
        importFile("held.bin", world.bytes(total.toInt(), seed = 7))
        assertIs<FileOfferVerdict.AlreadyReady>(device.engine.checkOffer(held))

        // An active receive continues (no second reservation).
        val active = world.manifestFor(world.bytes(total.toInt(), seed = 8))
        pulls.upsertPending(active.fileId, world.clock.now())
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(active))
        assertIs<FileOfferVerdict.Accept>(device.engine.checkOffer(active))
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(active.fileId)?.status)

        // DECLINED, NO_SPACE and FAILED are refused even when a pull row exists.
        for (status in listOf(FileReceiveStatus.DECLINED, FileReceiveStatus.NO_SPACE, FileReceiveStatus.FAILED)) {
            val ended = world.manifestFor(world.bytes(total.toInt(), seed = 9 + status.ordinal))
            pulls.upsertPending(ended.fileId, world.clock.now())
            receives.upsert(world.receiveRow(ended, status))
            assertEquals(
                FileRefusalReason.NOT_RETRYABLE,
                assertIs<FileOfferVerdict.Refuse>(device.engine.checkOffer(ended)).reason,
                "$status is terminal until the user downloads again",
            )
        }
    }

    // -- Helpers ---------------------------------------------------------------

    private suspend fun manifestOf(seed: Int = 0) = world.manifestFor(world.bytes(4096, seed), "gate.bin")

    private suspend fun importFile(name: String, bytes: ByteArray, keepCopy: Boolean = true) =
        world.store.importHeld(FileSource.LocalPath(world.source(name, bytes)), name, null, keepCopy)

    private fun part(fileId: FileId): Path = world.paths.part(fileId)

    private fun messageWith(manifest: FileManifest) = world.chat.text(
        sender = AccountId("gate-sender"),
        attachments = listOf(
            MessageAttachment(manifest.fileId, manifest.fileName, manifest.mimeType, manifest.totalBytes),
        ),
    )
}
