@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.runtime.file

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileDescriptorStatus
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.orchestrator.file.FileWorld
import org.yapyap.orchestrator.file.PendingFilePullStatus
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The runtime facade: what this device has of each file (FileState), the stored-files list and
 * the change feed; the download/cancel decision is local (DECLINED, re-openable) and never
 * touches the wire by itself. Download and cancel run through the real pull coordinator
 * and receive engine, the only writers of the tables they change.
 */
class FileTransferServiceTest {
    private val world = FileWorld()

    @AfterTest
    fun closeWorld() = world.close()

    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val now = world.clock.now()
    private val receives get() = world.stores.fileReceives
    private val descriptors get() = world.stores.fileDescriptors
    private val pending get() = world.stores.pendingFilePulls

    private suspend fun TestScope.service(): DefaultFileTransferService {
        val engine = world.startEngine(this)
        return DefaultFileTransferService(
            descriptors = descriptors,
            receives = receives,
            pulls = pending,
            messages = world.stores.messages,
            files = world.files,
            control = world.pullCoordinator(engine, events = emptyFlow()),
            changes = listOf(descriptors, receives, pending),
        )
    }

    /** Every source reads as [size] bytes long, or as missing when null. */
    private fun sourcesAre(size: Long?) {
        world.files.sourceSize = { size }
    }

    private fun readyRow() = world.receiveRow(
        world.unhashedManifest(fileId),
        FileReceiveStatus.READY,
        contiguousBytes = 1_000L,
    )

    private fun declinedRow() =
        world.receiveRow(world.unhashedManifest(fileId, 300L * 1024 * 1024), FileReceiveStatus.DECLINED)

    private fun receiveRow(
        status: FileReceiveStatus,
        contiguousBytes: Long = 0L,
        id: FileId = fileId,
        createdAt: Instant = now,
    ) = world.receiveRow(world.unhashedManifest(id), status, contiguousBytes, at = createdAt)

    private fun heldDescriptor(source: FileSource) = descriptor(source, FileDescriptorStatus.HELD)

    private fun descriptor(
        source: FileSource,
        status: FileDescriptorStatus,
        id: FileId = fileId,
        createdAt: Instant = now,
    ) = world.descriptor(world.unhashedManifest(id), status, source, FileStorage.REFERENCE, createdAt)

    @Test
    fun cancelDownload_withoutReceive_dropsThePullWithoutADeclinedRow() = runTest {
        val service = service()
        pending.upsertPending(fileId, now)

        service.cancelDownload(fileId)

        assertNull(receives.find(fileId), "DECLINED is only a decision a receive actually made")
        assertNull(pending.find(fileId), "the pull row is dropped")
        // Abort is best-effort even with no live fetch.
        assertEquals(listOf(fileId), world.carrier.aborted)
        assertTrue(world.carrier.started.isEmpty())
    }

    @Test
    fun downloadFile_afterCancel_dropsRowAndStartsPull() = runTest {
        val service = service()
        receives.upsert(declinedRow())
        assertNotNull(receives.find(fileId))

        service.downloadFile(fileId)

        assertNull(receives.find(fileId), "DECLINED removed so PULL_OK can create the row")
        assertEquals(PendingFilePullStatus.PENDING, pending.find(fileId)?.status)
        assertEquals(listOf(fileId to true), world.carrier.started, "a user download asks at once")
    }

    @Test
    fun downloadFile_whenReady_isNoop() = runTest {
        sourcesAre(1_000L)
        val service = service()
        receives.upsert(readyRow())
        descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/ready")))

        service.downloadFile(fileId)

        assertTrue(world.carrier.started.isEmpty(), "READY needs no request")
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
    }

    @Test
    fun cancelDownload_whenReady_keepsReady() = runTest {
        val service = service()
        receives.upsert(readyRow())

        service.cancelDownload(fileId)

        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
    }

    @Test
    fun fileState_neverSeen_isNotDownloaded() = runTest {
        assertEquals(FileState.NotDownloaded, service().fileState(fileId))
    }

    @Test
    fun fileState_declined_isNotDownloaded() = runTest {
        val service = service()
        receives.upsert(receiveRow(FileReceiveStatus.DECLINED))

        assertEquals(FileState.NotDownloaded, service.fileState(fileId))
    }

    @Test
    fun fileState_noSpace_isNoSpace() = runTest {
        val service = service()
        receives.upsert(receiveRow(FileReceiveStatus.NO_SPACE))

        assertEquals(FileState.NoSpace, service.fileState(fileId))
    }

    @Test
    fun fileState_failed_isFailed() = runTest {
        val service = service()
        receives.upsert(receiveRow(FileReceiveStatus.FAILED))

        assertEquals(FileState.Failed, service.fileState(fileId))
    }

    @Test
    fun fileState_inFlightAndStalled_areReceivingWithTheirPrefix() = runTest {
        val service = service()
        receives.upsert(receiveRow(FileReceiveStatus.IN_FLIGHT, contiguousBytes = 400L))
        assertEquals(FileState.Receiving(400L, 1_000L, stalled = false), service.fileState(fileId))

        receives.updateStatus(fileId, FileReceiveStatus.STALLED, now)
        assertEquals(FileState.Receiving(400L, 1_000L, stalled = true), service.fileState(fileId))
    }

    @Test
    fun fileState_pullRowWithoutBytes_isRequesting() = runTest {
        val service = service()
        pending.upsertPending(fileId, now)
        assertEquals(FileState.Requesting(unavailable = false), service.fileState(fileId))

        pending.setUnavailable(fileId, now)
        assertEquals(FileState.Requesting(unavailable = true), service.fileState(fileId))
    }

    @Test
    fun fileState_deletedMarker_isNotDownloaded() = runTest {
        sourcesAre(1_000L)
        val service = service()
        descriptors.upsert(descriptor(FileSource.ContentUri("content://x/1"), FileDescriptorStatus.DELETED))

        assertEquals(FileState.NotDownloaded, service.fileState(fileId), "a deleted file offers a plain download")
    }

    @Test
    fun fileState_heldContentUri_isAvailableWithTheUri() = runTest {
        val uri = "content://media/picker/0/com.android.providers.media.photopicker/media/42"
        sourcesAre(1_000L)
        val service = service()
        receives.upsert(readyRow())
        descriptors.upsert(heldDescriptor(FileSource.ContentUri(uri)))

        assertEquals(
            FileState.Available(FileSource.ContentUri(uri)),
            service.fileState(fileId),
            "a sent content URI is opened through the same surface as a store copy",
        )
    }

    @Test
    fun fileState_heldSourceThatNoLongerExists_isNotDownloaded() = runTest {
        sourcesAre(null)
        val service = service()
        receives.upsert(readyRow())
        descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://media/picker/0/gone")))

        assertEquals(
            FileState.NotDownloaded,
            service.fileState(fileId),
            "a source that no longer exists is not openable"
        )
    }

    @Test
    fun downloadFile_heldButBytesGone_marksSourceLostAndPulls() = runTest {
        sourcesAre(null)
        val service = service()
        receives.upsert(readyRow())
        descriptors.upsert(heldDescriptor(FileSource.LocalPath(Path("/no/such/copy"))))

        service.downloadFile(fileId)

        assertEquals(FileDescriptorStatus.SOURCE_LOST, descriptors.findById(fileId)?.status)
        assertEquals(listOf(fileId to true), world.carrier.started, "bytes removed by hand are fetched again")
        assertEquals(FileState.Requesting(unavailable = false), service.fileState(fileId))
    }

    @Test
    fun downloadFile_heldAndReadable_isNoop() = runTest {
        sourcesAre(1_000L)
        val service = service()
        descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))

        service.downloadFile(fileId)

        assertTrue(world.carrier.started.isEmpty())
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(fileId)?.status)
    }

    @Test
    fun storedFiles_listsHeldLostAndArriving_notDeleted_newestFirst() = runTest {
        sourcesAre(1_000L)
        val service = service()
        val held = FileId("a".repeat(64))
        val lost = FileId("b".repeat(64))
        val deleted = FileId("c".repeat(64))
        val arriving = FileId("d".repeat(64))
        descriptors.upsert(
            descriptor(
                FileSource.ContentUri("content://x/a"),
                FileDescriptorStatus.HELD,
                held,
                epochSeconds(1L)
            )
        )
        descriptors.upsert(
            descriptor(
                FileSource.ContentUri("content://x/b"),
                FileDescriptorStatus.SOURCE_LOST,
                lost,
                epochSeconds(2L)
            )
        )
        descriptors.upsert(
            descriptor(
                FileSource.ContentUri("content://x/c"),
                FileDescriptorStatus.DELETED,
                deleted,
                epochSeconds(3L)
            )
        )
        receives.upsert(
            receiveRow(
                FileReceiveStatus.IN_FLIGHT,
                contiguousBytes = 10L,
                id = arriving,
                createdAt = epochSeconds(4L)
            )
        )

        val stored = service.storedFiles()

        assertEquals(listOf(arriving, lost, held), stored.map { it.fileId })
        assertEquals(FileState.Receiving(10L, 1_000L, stalled = false), stored[0].state)
        assertNull(stored[0].storage, "a file still arriving uses no store copy yet")
        assertEquals(FileState.NotDownloaded, stored[1].state)
        assertEquals(FileState.Available(FileSource.ContentUri("content://x/a")), stored[2].state)
        assertEquals(FileStorage.REFERENCE, stored[2].storage)
    }

    @Test
    fun storedFiles_originIsTheEarliestMessageAttachingTheFile() = runTest {
        sourcesAre(1_000L)
        val service = service()
        descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))
        val room = world.chat.addRoom()
        attach(room, AccountId("bob"), at = 2_000L)
        val earliest = attach(room, AccountId("alice"), at = 1_000L)

        val origin = assertNotNull(service.storedFiles().single().origin)

        assertEquals(FileOrigin(earliest, room, AccountId("alice"), epochSeconds(1_000L)), origin)
    }

    @Test
    fun storedFiles_withoutAMessage_hasNoOrigin() = runTest {
        sourcesAre(1_000L)
        val service = service()
        descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))

        assertNull(service.storedFiles().single().origin, "a send still preparing has no message yet")
    }

    @Test
    fun fileChanges_namesTheFileOnEveryTableItsStateReadsFrom() = runTest {
        val service = service()
        val seen = async(start = CoroutineStart.UNDISPATCHED) { service.fileChanges.take(3).toList() }
        // The merged feed subscribes each store in its own child: let them start before writing.
        runCurrent()

        pending.upsertPending(fileId, now)
        receives.upsert(receiveRow(FileReceiveStatus.IN_FLIGHT))
        descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))

        assertEquals(listOf(fileId, fileId, fileId), seen.await())
    }

    private suspend fun attach(room: RoomId, sender: AccountId, at: Long): MessageId = world.chat.store(
        world.chat.text(
            sender,
            room = room,
            at = at,
            attachments = listOf(MessageAttachment(fileId, "a.bin", null, 1_000L)),
        ),
    ).messageId
}
