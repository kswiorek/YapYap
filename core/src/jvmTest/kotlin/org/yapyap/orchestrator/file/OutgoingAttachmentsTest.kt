package org.yapyap.orchestrator.file

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.JvmFileAccess
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.MAX_FILE_NAME_BYTES
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileSendState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private class NoopCarrier : FileCarrier {
    override val fileEvents: Flow<FileEvent> = emptyFlow()
    override suspend fun pushFile(fileId: FileId, target: AccountId) = Unit
    override suspend fun cancelFile(fileId: FileId, target: AccountId) = Unit
    override suspend fun sendState(fileId: FileId) = emptyMap<AccountId, FileSendState>()
    override suspend fun startFilePull(fileId: FileId, immediate: Boolean) = Unit
    override suspend fun abortLargeFile(fileId: FileId, reason: LargeFileAbortReason) =
        Unit
    override suspend fun endIncoming(fileId: FileId, end: org.yapyap.routing.file.port.FileReceiveEnd) = Unit
}

/** Records the descriptors imports created, so a test can assert they are gone after a release. */
private class RecordingDescriptorStore(
    private val delegate: FileDescriptorStore,
) : FileDescriptorStore {
    val imported = mutableSetOf<FileId>()

    override suspend fun findById(fileId: FileId): FileDescriptor? = delegate.findById(fileId)

    override suspend fun deleted(): List<FileDescriptor> = delegate.deleted()

    override suspend fun upsert(descriptor: FileDescriptor) {
        imported += descriptor.fileId
        delegate.upsert(descriptor)
    }

    override suspend fun deleteById(fileId: FileId) = delegate.deleteById(fileId)

    override suspend fun setStatus(fileId: FileId, status: FileDescriptorStatus) =
        delegate.setStatus(fileId, status)

    override suspend fun markSourceLost(fileId: FileId) = delegate.markSourceLost(fileId)

    override suspend fun markHeld(descriptor: FileDescriptor) = delegate.markHeld(descriptor)
}

class OutgoingAttachmentsTest {
    private val crypto = DefaultCryptoProvider()
    private val files = JvmFileAccess()

    private class Rig(
        val db: YapYapDatabase,
        val storeDir: Path,
        val work: Path,
        val descriptors: RecordingDescriptorStore,
        val pins: FilePins,
        val svc: DefaultOutgoingAttachments,
    )

    private suspend fun rig(access: FileAccess = files): Rig {
        val db = openMemoryDatabase().database
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-send-${Uuid.random()}")
        files.createDirectories(work)
        val storeDir = Path(work.toString(), "store")
        val descriptors = RecordingDescriptorStore(DefaultFileDescriptorStore(db))
        val store = DefaultFileStore(descriptors, crypto, access, storeDir)
        val pins = FilePins()
        val svc = DefaultOutgoingAttachments(
            store,
            pins,
            descriptors,
            access,
            NoopCarrier(),
            DefaultMessageRepository(db)
        )
        return Rig(db, storeDir, work, descriptors, pins, svc)
    }

    private suspend fun writeSource(dir: Path, name: String, size: Int): Path {
        val p = Path(dir.toString(), name)
        files.openAppendWriter(p, null).use {
            it.write(ByteArray(size) { i -> (i % 251).toByte() })
            it.flushAndSync()
        }
        return p
    }

    private fun picked(path: Path, keepCopy: Boolean = true) =
        PickedFile(path.name, null, FileSource.LocalPath(Path(path.toString())), keepCopy)

    private fun storeFileNames(storeDir: Path): List<String> =
        File(storeDir.toString()).list()?.sorted().orEmpty()

    @Test
    fun unreadableSource_isFileUnreadableNotException() = runTest {
        val r = rig()
        val result = r.svc.prepare(
            listOf(PickedFile("nope.bin", null, FileSource.LocalPath(Path("/no/such/file.bin")), keepCopy = true)),
            onProgress = { _, _ -> },
        )
        assertIs<SendRefusal.FileUnreadable>(assertIs<PrepareResult.Refused>(result).refusal)
    }

    @Test
    fun refusalPartWay_releasesTheCopiesAlreadyMade() = runTest {
        var vanishes: Path? = null
        // Sized at the start, deleted while the first file hashes: the second import finds it unreadable.
        val vanishing = object : FileAccess by files {
            override suspend fun openReader(source: FileSource): PositionedHandle {
                val path = (source as FileSource.LocalPath).path
                if (path.name == "first.bin") vanishes?.let { files.delete(it) }
                return files.openReader(source)
            }
        }
        val r = rig(vanishing)
        val first = writeSource(r.work, "first.bin", 2_000_000)
        val gone = writeSource(r.work, "gone.bin", 1_000)
        vanishes = gone
        val result = r.svc.prepare(listOf(picked(first), picked(gone)), onProgress = { _, _ -> })
        assertIs<SendRefusal.FileUnreadable>(assertIs<PrepareResult.Refused>(result).refusal)
        assertEquals(emptyList(), storeFileNames(r.storeDir), "the first file's copy must be released")
        assertTrue(
            r.descriptors.imported.isNotEmpty() && r.descriptors.imported.none { r.descriptors.findById(it) != null },
            "no descriptor survives the release: ${r.descriptors.imported}",
        )
    }

    @Test
    fun cancelMidHash_leavesNoCopy_ofEitherFile() = runTest {
        val secondRead = CompletableDeferred<Unit>()
        val stalling = object : FileAccess by files {
            override suspend fun openReader(source: FileSource): PositionedHandle {
                val real = files.openReader(source)
                if ((source as FileSource.LocalPath).path.name != "second.bin") return real
                return object : PositionedHandle by real {
                    var reads = 0
                    override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int {
                        if (reads++ > 0) {
                            secondRead.complete(Unit)
                            awaitCancellation()
                        }
                        return real.readAt(offset, buf, bufOffset, length)
                    }

                    override suspend fun readFully(offset: Long, buf: ByteArray, length: Int): Int {
                        var total = 0
                        while (total < length) {
                            val n = readAt(offset + total, buf, total, length - total)
                            if (n <= 0) break
                            total += n
                        }
                        return total
                    }
                }
            }
        }
        val r = rig(stalling)
        val first = writeSource(r.work, "first.bin", 1_500_000)
        val second = writeSource(r.work, "second.bin", 3_000_000)
        val job = launch(Dispatchers.Default) {
            r.svc.prepare(listOf(picked(first), picked(second)), onProgress = { _, _ -> })
        }
        secondRead.await()
        assertEquals(2, storeFileNames(r.storeDir).size, "first copy and second tmp exist mid-hash")
        job.cancelAndJoin()
        assertEquals(emptyList(), storeFileNames(r.storeDir), "cancel must leave no copy")
        assertTrue(
            r.descriptors.imported.isNotEmpty() && r.descriptors.imported.none { r.descriptors.findById(it) != null },
            "no descriptor survives the cancel: ${r.descriptors.imported}",
        )
    }

    @Test
    fun progress_isPerByte_andTheSendsCopiesStayHeld() = runTest {
        val r = rig()
        val a = writeSource(r.work, "a.bin", 3_000_000)
        val b = writeSource(r.work, "b.bin", 1_000_000)
        val progress = mutableListOf<Pair<Long, Long>>()
        val result = r.svc.prepare(listOf(picked(a), picked(b))) { hashed, total -> progress += hashed to total }
        val attachments = assertIs<PrepareResult.Ready>(result).attachments
        assertTrue(progress.size > 20, "progress must move while a file hashes, got ${progress.size} updates")
        assertEquals(progress, progress.sortedBy { it.first })
        assertEquals(4_000_000L to 4_000_000L, progress.last())
        assertEquals(attachments.map { it.fileId }.toSet(), r.pins.pinned(), "the send's copies stay pinned")
        for (attachment in attachments) {
            assertNotNull(r.descriptors.findById(attachment.fileId), "a prepared copy is held")
        }
        assertEquals(attachments.map { it.fileId.value }.toSet(), storeFileNames(r.storeDir).toSet())
    }

    @Test
    fun release_afterFailedAppend_deletesOnlyWhatThisSendCreated() = runTest {
        val r = rig()
        val older = writeSource(r.work, "older.bin", 1_000_000)
        val olderSend = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(older))) { _, _ -> })
        r.svc.confirm(olderSend.attachments)
        val fresh = writeSource(r.work, "fresh.bin", 1_200_000)
        val send = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(older), picked(fresh))) { _, _ -> })
        r.svc.release(send.attachments)
        val (olderId, freshId) = send.attachments.map { it.fileId }
        assertTrue(r.descriptors.findById(olderId) != null, "a copy an earlier send made stays")
        assertNull(r.descriptors.findById(freshId))
        assertEquals(listOf(olderId.value), storeFileNames(r.storeDir))
    }

    @Test
    fun cleanTmp_deletesPartialCopies() = runTest {
        val r = rig()
        files.createDirectories(r.storeDir)
        val tmp = Path(r.storeDir.toString(), "tmp-123-abc")
        files.openAppendWriter(tmp, null).use { it.write(ByteArray(10)); it.flushAndSync() }
        assertTrue(files.exists(tmp))
        r.svc.cleanTmp()
        assertTrue(!files.exists(tmp), "killed send partial cleaned on start")
    }

    @Test
    fun twoSendsOfOneFile_theFailedOneNeverDeletesWhatTheOtherNeeds() = runTest {
        val r = rig()
        val source = writeSource(r.work, "shared.bin", 1_000_000)
        // A creates the copy; B imports the same bytes while A is still on its way to the DAG.
        val a = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        val b = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        val fileId = a.attachments.single().fileId
        // A's append fails: B still holds a pin, so the copy stays.
        r.svc.release(a.attachments)
        assertTrue(r.descriptors.findById(fileId) != null, "B's file survives A's release")
        assertEquals(listOf(fileId.value), storeFileNames(r.storeDir))
        // B lands: the copy is referenced from now on.
        r.svc.confirm(b.attachments)
        assertTrue(r.descriptors.findById(fileId) != null)
    }

    @Test
    fun theLastFailedSendOfAFile_deletesTheCopyItCreated() = runTest {
        val r = rig()
        val source = writeSource(r.work, "shared.bin", 1_000_000)
        val a = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        val b = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        r.svc.release(a.attachments)
        r.svc.release(b.attachments)
        assertNull(r.descriptors.findById(a.attachments.single().fileId))
        assertEquals(emptyList(), storeFileNames(r.storeDir))
    }

    @Test
    fun longNamesAndOddMimeTypes_areTrimmedBeforeImport_neverRefusedAfterHashing() {
        val long = "a".repeat(200) + ".jpeg"
        val trimmed = DefaultOutgoingAttachments.displayFileName(long)
        assertTrue(trimmed.length <= MAX_FILE_NAME_CHARS && trimmed.endsWith(".jpeg"), trimmed)
        // Multi-byte names are capped in bytes too, and never split a surrogate pair.
        val emoji = "😀".repeat(100) + ".png"
        val trimmedEmoji = DefaultOutgoingAttachments.displayFileName(emoji)
        assertTrue(trimmedEmoji.encodeToByteArray().size <= MAX_FILE_NAME_BYTES, trimmedEmoji)
        assertTrue(trimmedEmoji.endsWith(".png"))
        val lonePair = trimmedEmoji.indices.any { i ->
            trimmedEmoji[i].isHighSurrogate() && trimmedEmoji.getOrNull(i + 1)?.isLowSurrogate() != true
        }
        assertTrue(!lonePair, "no half surrogate pair left: $trimmedEmoji")
        assertEquals("file", DefaultOutgoingAttachments.displayFileName("   "))
        assertEquals("photo.jpg", DefaultOutgoingAttachments.displayFileName("photo.jpg"))
        assertNull(DefaultOutgoingAttachments.displayMimeType(""))
        assertNull(DefaultOutgoingAttachments.displayMimeType("x".repeat(200)))
        assertEquals("image/png", DefaultOutgoingAttachments.displayMimeType("image/png"))
        // Whatever comes out is a valid attachment.
        DagPayload.Attachment(FileId("f".repeat(64)), trimmedEmoji, null, 1)
    }
}
