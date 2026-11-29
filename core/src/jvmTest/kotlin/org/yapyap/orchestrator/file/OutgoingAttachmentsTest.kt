package org.yapyap.orchestrator.file

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.JvmFileAccess
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.MAX_FILE_NAME_BYTES
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileManifest
import org.yapyap.routing.file.port.FileSendState
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.importHeld
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

private open class NoopCarrier : FileCarrier {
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

    var unreferencedCalls = 0

    override suspend fun unreferenced(): List<FileDescriptor> {
        unreferencedCalls++
        return delegate.unreferenced()
    }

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

/**
 * Counts startup-pass [cleanTmp] runs and can hold one inside [stall] or make it fail with
 * [cleanTmpFailure], so a test controls when (and whether) the pass reaches its end. Counts
 * [delete] calls and can make them fail with [deleteFailure].
 */
private class RecordingFileStore(
    private val delegate: FileStore,
) : FileStore by delegate {
    var cleanTmpCalls = 0
    var stall: CompletableDeferred<Unit>? = null
    var cleanTmpFailure: Exception? = null
    var deleteCalls = 0
    var deleteFailure: Exception? = null

    override suspend fun cleanTmp() {
        cleanTmpCalls++
        stall?.await()
        cleanTmpFailure?.let { throw it }
        delegate.cleanTmp()
    }

    override suspend fun delete(fileId: FileId) {
        deleteCalls++
        deleteFailure?.let { throw it }
        delegate.delete(fileId)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OutgoingAttachmentsTest {
    private val crypto = DefaultCryptoProvider()
    private val files = JvmFileAccess()

    private class Rig(
        val db: YapYapDatabase,
        val storeDir: Path,
        val work: Path,
        val store: FileStore,
        val descriptors: RecordingDescriptorStore,
        val messages: DefaultMessageRepository,
        val rooms: DefaultRoomRepository,
        val svc: DefaultOutgoingAttachments,
    )

    private suspend fun rig(
        access: FileAccess = files,
        carrier: FileCarrier = NoopCarrier(),
        decorateStore: (FileStore) -> FileStore = { it },
    ): Rig {
        val db = openMemoryDatabase().database
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-send-${Uuid.random()}")
        files.createDirectories(work)
        val storeDir = Path(work.toString(), "store")
        val descriptors = RecordingDescriptorStore(DefaultFileDescriptorStore(db))
        val store = decorateStore(DefaultFileStore(descriptors, crypto, access, storeDir))
        val messages = DefaultMessageRepository(db)
        val svc = DefaultOutgoingAttachments(
            store,
            descriptors,
            access,
            carrier,
            messages,
        )
        return Rig(db, storeDir, work, store, descriptors, messages, DefaultRoomRepository(db), svc)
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

    /** Sizes every source, but deletes [victim] just before [trigger]'s reader opens. */
    private fun accessThatDeletesOnFirstRead(trigger: String, victim: () -> Path?): FileAccess =
        object : FileAccess by files {
            override suspend fun openReader(source: FileSource): PositionedHandle {
                val path = (source as FileSource.LocalPath).path
                if (path.name == trigger) victim()?.let { files.delete(it) }
                return files.openReader(source)
            }
        }

    /** A [FileAccess] whose reader for [stalled] parks after its first read and then fires [reached]. */
    private fun stallingAccess(stalled: String, reached: CompletableDeferred<Unit>): FileAccess =
        object : FileAccess by files {
            override suspend fun openReader(source: FileSource): PositionedHandle {
                val real = files.openReader(source)
                if ((source as FileSource.LocalPath).path.name != stalled) return real
                return object : PositionedHandle by real {
                    var reads = 0
                    override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int {
                        if (reads++ > 0) {
                            reached.complete(Unit)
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

    private fun attachmentOf(descriptor: FileDescriptor) = DagPayload.Attachment(
        fileId = descriptor.fileId,
        fileName = descriptor.fileName,
        mimeType = descriptor.mimeType,
        totalBytes = descriptor.totalBytes,
    )

    /** Lands a message referencing [attachments], as the DAG append of a successful send does. */
    private suspend fun Rig.land(attachments: List<DagPayload.Attachment>) {
        val landingRoom = RoomId(Uuid.random())
        rooms.ensureRoomExists(landingRoom, RoomType.UNKNOWN, "")
        messages.insert(
            payload = DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = landingRoom,
                senderAccountId = AccountId("landed-sender"),
                authorDeviceId = PeerId("landed-device"),
                prevIds = emptyList(),
                createdAt = epochSeconds(1_000_000L),
                text = "landed",
                attachments = attachments,
                authorSignature = byteArrayOf(0x01),
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
    }

    @Test
    fun unreadableSource_isFileUnreadableNotException() = runTest {
        val r = rig()
        val result = r.svc.prepare(
            listOf(PickedFile("nope.bin", null, FileSource.LocalPath(Path("/no/such/file.bin")), keepCopy = true)),
            onProgress = { _, _ -> },
        )
        assertIs<SendRefusal.FileUnreadable>(assertIs<PrepareResult.Refused>(result).refusal)
    }

    /**
     * A file another send released between our import and our pin is imported again; when that
     * also races, the bytes are readable, so the refusal is [SendRefusal.SendFailed], not a
     * misreported [SendRefusal.FileUnreadable].
     */
    @Test
    fun importThatRacesThePinTwice_isSendFailed_notFileUnreadable() = runTest {
        val db = openMemoryDatabase().database
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-race-${Uuid.random()}")
        files.createDirectories(work)
        val source = writeSource(work, "raced.bin", 1_000)
        var imports = 0
        val racingStore = object : FileStore {
            override suspend fun import(
                source: FileSource,
                fileName: String,
                mimeType: String?,
                keepCopy: Boolean,
                onBytes: (Long) -> Unit,
            ): ImportResult {
                imports++
                onBytes(1_000)
                return ImportResult.Imported(
                    FileDescriptor(
                        fileId = FileId(imports.toString().repeat(64)),
                        fileName = fileName,
                        mimeType = mimeType,
                        totalBytes = 1_000,
                        blockSize = 1024 * 1024,
                        blockHashes = emptyList(),
                        storage = FileStorage.COPY,
                        source = source,
                        status = FileDescriptorStatus.HELD,
                        createdAt = Instant.DISTANT_PAST,
                    ),
                )
            }

            override suspend fun markSourceLost(fileId: FileId) = error("not used")
            override suspend fun adoptReceived(part: Path, manifest: FileManifest): Boolean = error("not used")
            override suspend fun delete(fileId: FileId) = error("not used")
            override suspend fun markDeleted(fileId: FileId) = error("not used")
            override suspend fun clearDeleted(fileId: FileId) = error("not used")
            override suspend fun cleanTmp() = Unit
        }
        // The descriptor is gone by the time the pin's findById looks: the other send deleted it.
        val vanished = object : FileDescriptorReader {
            override suspend fun findById(fileId: FileId): FileDescriptor? = null
            override suspend fun deleted(): List<FileDescriptor> = emptyList()
            override suspend fun unreferenced(): List<FileDescriptor> = emptyList()
        }
        val svc = DefaultOutgoingAttachments(racingStore, vanished, files, NoopCarrier(), DefaultMessageRepository(db))

        val result = svc.prepare(listOf(picked(source))) { _, _ -> }

        assertEquals(SendRefusal.SendFailed, assertIs<PrepareResult.Refused>(result).refusal)
        assertEquals(2, imports, "the import is retried once after the race")
    }

    @Test
    fun refusalPartWay_releasesTheCopiesAlreadyMade() = runTest {
        var vanishes: Path? = null
        // Sized at the start, deleted while the first file hashes: the second import finds it unreadable.
        val r = rig(accessThatDeletesOnFirstRead("first.bin") { vanishes })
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
        val r = rig(stallingAccess("second.bin", secondRead))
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
    fun failedDeleteDuringRelease_keepsTheRefusal_andLeavesTheDescriptor() = runTest {
        lateinit var recording: RecordingFileStore
        var vanishes: Path? = null
        val r = rig(
            access = accessThatDeletesOnFirstRead("first.bin") { vanishes },
            decorateStore = { store -> RecordingFileStore(store).also { recording = it } },
        )
        val first = writeSource(r.work, "first.bin", 1_000_000)
        val gone = writeSource(r.work, "gone.bin", 1_000)
        vanishes = gone
        recording.deleteFailure = IOException("copy is undeletable")

        val result = r.svc.prepare(listOf(picked(first), picked(gone))) { _, _ -> }

        assertEquals(SendRefusal.FileUnreadable, assertIs<PrepareResult.Refused>(result).refusal)
        assertEquals(1, recording.deleteCalls, "the refusal released the first file's copy")
        val leftover = r.descriptors.imported.single()
        assertNotNull(r.descriptors.findById(leftover), "a failed delete leaves the descriptor")
        assertEquals(listOf(leftover.value), storeFileNames(r.storeDir), "and its bytes")
        // The next start's pass retries the delete: the descriptor really was left for it.
        recording.deleteFailure = null
        val next = DefaultOutgoingAttachments(r.store, r.descriptors, files, NoopCarrier(), r.messages)
        val after = writeSource(r.work, "after.bin", 300_000)
        val nextSend = assertIs<PrepareResult.Ready>(next.prepare(listOf(picked(after))) { _, _ -> })

        assertNull(r.descriptors.findById(leftover), "the next startup pass deletes the leftover")
        assertEquals(listOf(nextSend.attachments.single().fileId.value), storeFileNames(r.storeDir))
    }

    @Test
    fun failedDeleteDuringCancelledPrepare_keepsCancellation() = runTest {
        lateinit var recording: RecordingFileStore
        val secondRead = CompletableDeferred<Unit>()
        val r = rig(
            access = stallingAccess("second.bin", secondRead),
            decorateStore = { store -> RecordingFileStore(store).also { recording = it } },
        )
        val first = writeSource(r.work, "first.bin", 1_500_000)
        val second = writeSource(r.work, "second.bin", 3_000_000)
        recording.deleteFailure = IOException("copy is undeletable")
        var cancellation: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                r.svc.prepare(listOf(picked(first), picked(second))) { _, _ -> }
            } catch (e: CancellationException) {
                cancellation = e
                throw e
            }
        }
        secondRead.await()

        job.cancelAndJoin()

        assertIs<CancellationException>(cancellation, "the cancel still surfaces, not the failed delete")
        assertTrue(job.isCancelled)
        assertEquals(1, recording.deleteCalls, "the cancel released the first file's copy")
        val leftover = r.descriptors.imported.single()
        assertNotNull(r.descriptors.findById(leftover), "a failed delete leaves the descriptor")
        assertEquals(listOf(leftover.value), storeFileNames(r.storeDir), "and its bytes")
    }

    @Test
    fun importRetry_progressNeverExceedsTheFileTotal_andEndsAtIt() = runTest {
        val db = openMemoryDatabase().database
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-progress-${Uuid.random()}")
        files.createDirectories(work)
        val total = 300_000L
        val source = writeSource(work, "raced.bin", total.toInt())
        val descriptor = FileDescriptor(
            fileId = FileId("2".repeat(64)),
            fileName = "raced.bin",
            mimeType = null,
            totalBytes = total,
            blockSize = 128 * 1024,
            blockHashes = emptyList(),
            storage = FileStorage.COPY,
            source = FileSource.LocalPath(source),
            status = FileDescriptorStatus.HELD,
            createdAt = Instant.DISTANT_PAST,
        )
        var imports = 0
        val racingStore = object : FileStore {
            override suspend fun import(
                source: FileSource,
                fileName: String,
                mimeType: String?,
                keepCopy: Boolean,
                onBytes: (Long) -> Unit,
            ): ImportResult {
                imports++
                // The retried copy hashes the same bytes again, as a real import does.
                var reported = 0L
                while (reported < total) {
                    val chunk = minOf(128L * 1024, total - reported)
                    onBytes(chunk)
                    reported += chunk
                }
                return ImportResult.Imported(descriptor)
            }

            override suspend fun markSourceLost(fileId: FileId) = error("not used")
            override suspend fun adoptReceived(part: Path, manifest: FileManifest): Boolean = error("not used")
            override suspend fun delete(fileId: FileId) = error("not used")
            override suspend fun markDeleted(fileId: FileId) = error("not used")
            override suspend fun clearDeleted(fileId: FileId) = error("not used")
            override suspend fun cleanTmp() = Unit
        }
        // Gone while the first pin looks, there on the retry: a concurrent release and re-import.
        var finds = 0
        val raced = object : FileDescriptorReader {
            override suspend fun findById(fileId: FileId): FileDescriptor? = if (++finds > 1) descriptor else null
            override suspend fun deleted(): List<FileDescriptor> = emptyList()
            override suspend fun unreferenced(): List<FileDescriptor> = emptyList()
        }
        val svc = DefaultOutgoingAttachments(racingStore, raced, files, NoopCarrier(), DefaultMessageRepository(db))
        val progress = mutableListOf<Pair<Long, Long>>()

        val result =
            svc.prepare(listOf(picked(source))) { hashed, reportedTotal -> progress += hashed to reportedTotal }

        assertIs<PrepareResult.Ready>(result)
        assertEquals(2, imports, "the vanished descriptor forces one retry")
        assertTrue(progress.isNotEmpty(), "the retried import reported progress too")
        assertTrue(
            progress.all { (hashed, reportedTotal) -> reportedTotal == total && hashed in 0..reportedTotal },
            "progress never runs past the file total: $progress",
        )
        assertEquals(2, progress.count { it.first == total }, "each attempt ends at the total: $progress")
        assertEquals(total to total, progress.last())
    }

    @Test
    fun progress_isPerByte_andReleaseDropsTheCopies() = runTest {
        val r = rig()
        val a = writeSource(r.work, "a.bin", 3_000_000)
        val b = writeSource(r.work, "b.bin", 1_000_000)
        val progress = mutableListOf<Pair<Long, Long>>()
        val result = r.svc.prepare(listOf(picked(a), picked(b))) { hashed, total -> progress += hashed to total }
        val attachments = assertIs<PrepareResult.Ready>(result).attachments
        assertTrue(progress.size > 20, "progress must move while a file hashes, got ${progress.size} updates")
        assertEquals(progress, progress.sortedBy { it.first })
        assertEquals(4_000_000L to 4_000_000L, progress.last())
        for (attachment in attachments) {
            assertNotNull(r.descriptors.findById(attachment.fileId), "a prepared copy is held")
        }
        assertEquals(attachments.map { it.fileId.value }.toSet(), storeFileNames(r.storeDir).toSet())
        // The pin count is per file and balanced: one release drops exactly what prepare pinned.
        r.svc.release(attachments)
        for (attachment in attachments) {
            assertNull(r.descriptors.findById(attachment.fileId), "the release removes the pinned copy")
        }
        assertEquals(emptyList(), storeFileNames(r.storeDir))
    }

    @Test
    fun release_afterFailedAppend_keepsAReferencedFile_andDeletesTheRest() = runTest {
        val r = rig()
        val older = writeSource(r.work, "older.bin", 1_000_000)
        val olderSend = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(older))) { _, _ -> })
        // The first message landed: its attachment references the file from now on.
        r.land(olderSend.attachments)
        r.svc.confirm(olderSend.attachments)
        val fresh = writeSource(r.work, "fresh.bin", 1_200_000)
        val send = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(older), picked(fresh))) { _, _ -> })
        r.svc.release(send.attachments)
        val (olderId, freshId) = send.attachments.map { it.fileId }
        assertTrue(r.descriptors.findById(olderId) != null, "a message references the copy, so it stays")
        assertNull(r.descriptors.findById(freshId))
        assertEquals(listOf(olderId.value), storeFileNames(r.storeDir))
    }

    @Test
    fun start_runsTheStartupPass_cleansTmpAndUnreferencedDescriptors() = runTest {
        val r = rig()
        files.createDirectories(r.storeDir)
        val tmp = Path(r.storeDir.toString(), "tmp-crashed-send")
        files.openAppendWriter(tmp, null).use {
            it.write(ByteArray(10))
            it.flushAndSync()
        }
        // A crash between import and append leaves the descriptor with no message.
        val orphan = r.store.importHeld(
            FileSource.LocalPath(writeSource(r.work, "orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val kept = r.store.importHeld(
            FileSource.LocalPath(writeSource(r.work, "kept.bin", 90_000)), "kept.bin", null, keepCopy = true,
        )
        r.land(listOf(attachmentOf(kept)))

        // start() launches the pass; waiting for that child proves the launched pass ran to the end.
        coroutineScope { r.svc.start(this) }

        assertFalse(files.exists(tmp), "a killed send's partial copy is cleaned on start")
        assertNull(r.descriptors.findById(orphan.fileId), "a descriptor no message references is deleted")
        assertNotNull(r.descriptors.findById(kept.fileId), "a referenced descriptor survives")
        assertEquals(listOf(kept.fileId.value), storeFileNames(r.storeDir))
    }

    @Test
    fun prepare_waitsForTheStartupPass_beforeItReturns() = runTest {
        val r = rig()
        // Seeded before any send: what a crash between import and append leaves behind.
        val orphan = r.store.importHeld(
            FileSource.LocalPath(writeSource(r.work, "orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val kept = r.store.importHeld(
            FileSource.LocalPath(writeSource(r.work, "referenced.bin", 90_000)),
            "referenced.bin",
            null,
            keepCopy = true,
        )
        r.land(listOf(attachmentOf(kept)))
        val source = writeSource(r.work, "new.bin", 500_000)

        val send = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })

        assertNull(r.descriptors.findById(orphan.fileId), "prepare ran the startup pass before returning")
        assertNotNull(r.descriptors.findById(kept.fileId), "the message's file survives the pass")
        assertNotNull(r.descriptors.findById(send.attachments.single().fileId), "the new send's copy is held")
    }

    @Test
    fun cancelledStartupPass_isRetriedByTheNextPrepare() = runTest {
        lateinit var recording: RecordingFileStore
        val r = rig(decorateStore = { store -> RecordingFileStore(store).also { recording = it } })
        // What a crash between import and append leaves behind: only the pass can delete it.
        val orphan = r.store.importHeld(
            FileSource.LocalPath(writeSource(r.work, "orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val source = writeSource(r.work, "new.bin", 200_000)

        val stall = CompletableDeferred<Unit>()
        recording.stall = stall
        val job = launch { r.svc.prepare(listOf(picked(source))) { _, _ -> } }
        advanceUntilIdle()
        assertEquals(1, recording.cleanTmpCalls, "the first prepare runs the pass into cleanTmp")
        assertNotNull(r.descriptors.findById(orphan.fileId), "the cancelled pass never reached the orphans")

        job.cancelAndJoin()
        recording.stall = null
        stall.complete(Unit)

        val second = r.svc.prepare(listOf(picked(source))) { _, _ -> }

        assertIs<PrepareResult.Ready>(second)
        assertEquals(2, recording.cleanTmpCalls, "the cancelled pass must not have closed the gate")
        assertNull(r.descriptors.findById(orphan.fileId), "the retried pass deletes the orphan")
    }

    @Test
    fun startupPass_itemFailure_stillCompletesTheGate() = runTest {
        lateinit var recording: RecordingFileStore
        val r = rig(decorateStore = { store -> RecordingFileStore(store).also { recording = it } })
        val orphan = r.store.importHeld(
            FileSource.LocalPath(writeSource(r.work, "orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val source = writeSource(r.work, "new.bin", 200_000)
        recording.cleanTmpFailure = IOException("store dir is unreadable")

        val first = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        assertEquals(1, recording.cleanTmpCalls, "a failing cleanTmp does not stop the send")
        assertNull(r.descriptors.findById(orphan.fileId), "a failing item does not skip the orphan delete")

        assertTrue(first.attachments.isNotEmpty(), "the send still prepares its attachment")
        assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        assertEquals(1, recording.cleanTmpCalls, "the failed item still completed the gate")
        assertEquals(1, r.descriptors.unreferencedCalls, "the pass is not queried again once the gate closed")
    }

    @Test
    fun twoSendsOfOneFile_theFailedOneNeverDeletesWhatTheOtherNeeds() = runTest {
        val r = rig()
        val source = writeSource(r.work, "shared.bin", 1_000_000)
        // A creates the copy; B imports the same bytes while A is still on its way to the DAG.
        val a = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        val b = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        val fileId = a.attachments.single().fileId
        assertEquals(fileId, b.attachments.single().fileId)
        // A's append fails: B still holds a pin, so the copy stays.
        r.svc.release(a.attachments)
        assertTrue(r.descriptors.findById(fileId) != null, "B's pin keeps the file after A's release")
        assertEquals(listOf(fileId.value), storeFileNames(r.storeDir))
        // B is the last unpin and no message references the file: descriptor and bytes go.
        r.svc.release(b.attachments)
        assertNull(r.descriptors.findById(fileId))
        assertEquals(emptyList(), storeFileNames(r.storeDir))
    }

    @Test
    fun confirm_keepsTheDescriptor_nowThatTheMessageReferencesIt() = runTest {
        val r = rig()
        val source = writeSource(r.work, "sent.bin", 500_000)
        val send = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(source))) { _, _ -> })
        val fileId = send.attachments.single().fileId
        r.land(send.attachments)

        r.svc.confirm(send.attachments)

        assertNotNull(r.descriptors.findById(fileId), "confirm only unpins: the message's reference keeps the file")
        assertEquals(listOf(fileId.value), storeFileNames(r.storeDir))
    }

    @Test
    fun startPushes_reachesEveryFileMemberPairConcurrently() = runTest {
        val gate = CompletableDeferred<Unit>()
        val carrier = object : NoopCarrier() {
            val started = mutableListOf<Pair<FileId, AccountId>>()
            override suspend fun pushFile(fileId: FileId, target: AccountId) {
                started += fileId to target
                gate.await()
            }
        }
        val r = rig(carrier = carrier)
        val a = writeSource(r.work, "a.bin", 1_000)
        val b = writeSource(r.work, "b.bin", 2_000)
        val ready = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(a), picked(b))) { _, _ -> })
        val members = listOf(AccountId("member-1"), AccountId("member-2"), AccountId("member-3"))
        val expected = ready.attachments.flatMap { attachment -> members.map { attachment.fileId to it } }

        val job = launch { r.svc.startPushes(ready.attachments, members) }
        advanceUntilIdle()

        // A serial loop would have only the first pair waiting on the gate here.
        assertEquals(
            expected.toSet(),
            carrier.started.toSet(),
            "every (file, member) pair starts before any push finishes: ${carrier.started}",
        )
        assertEquals(expected.size, carrier.started.size, "each pair is pushed exactly once")
        gate.complete(Unit)
        job.join()
    }

    @Test
    fun failingPush_returnsNormally_andTheOtherPairsStillStart() = runTest {
        val broken = AccountId("broken-member")
        val carrier = object : NoopCarrier() {
            val attempted = mutableListOf<Pair<FileId, AccountId>>()
            override suspend fun pushFile(fileId: FileId, target: AccountId) {
                attempted += fileId to target
                if (target == broken) throw IOException("push refused")
            }
        }
        val r = rig(carrier = carrier)
        val a = writeSource(r.work, "a.bin", 1_000)
        val b = writeSource(r.work, "b.bin", 2_000)
        val ready = assertIs<PrepareResult.Ready>(r.svc.prepare(listOf(picked(a), picked(b))) { _, _ -> })
        val members = listOf(AccountId("member-1"), broken, AccountId("member-2"))
        val expected = ready.attachments.flatMap { attachment -> members.map { attachment.fileId to it } }

        // A push that cannot start is logged; the text is already on its way and the send goes on.
        r.svc.startPushes(ready.attachments, members)

        assertEquals(expected.toSet(), carrier.attempted.toSet(), "a failed pair does not skip the others")
        assertEquals(expected.size, carrier.attempted.size, "each pair is attempted exactly once")
        // Nothing released the send's copies: the failed push is not a failed send.
        for (attachment in ready.attachments) {
            assertNotNull(r.descriptors.findById(attachment.fileId), "the send's copy survives a failed push")
        }
        // The send's own path still confirms: the landed message keeps its files.
        r.land(ready.attachments)
        r.svc.confirm(ready.attachments)
        for (attachment in ready.attachments) {
            assertNotNull(r.descriptors.findById(attachment.fileId), "confirm after a failed push keeps the file")
        }
        assertEquals(ready.attachments.map { it.fileId.value }.toSet(), storeFileNames(r.storeDir).toSet())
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
