package org.yapyap.orchestrator.file

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.io.AppendHandle
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.JvmFileAccess
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.orchestrator.file.receive.FileRetention
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.FileId
import org.yapyap.protocol.blockSizeFor
import org.yapyap.routing.file.port.FileManifest
import org.yapyap.routing.file.port.PlaintextRead
import org.yapyap.testfixtures.TestFileIds
import org.yapyap.testfixtures.importHeld
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private class TickClock : Clock {
    private var t = Instant.fromEpochSeconds(1_700_000_000)
    override fun now(): Instant {
        t += 1.seconds
        return t
    }
}

class FileStoreJvmTest {
    private val crypto = DefaultCryptoProvider()
    private val files = JvmFileAccess()

    private suspend fun tempDir(prefix: String): Path {
        val dir = Path(SystemTemporaryDirectory.toString(), "$prefix-${Uuid.random()}")
        files.createDirectories(dir)
        return dir
    }

    private fun storeFileNames(storeDir: Path): List<String> =
        File(storeDir.toString()).list()?.sorted().orEmpty()

    private suspend fun quotaFor(
        db: YapYapDatabase,
        store: FileStore,
        work: Path,
        storeDir: Path,
        config: MutableStateFlow<OrchestratorConfig>,
    ): FileRetention {
        val receives = DefaultFileReceiveStore(db)
        val descriptors = DefaultFileDescriptorStore(db)
        val paths = ReceivePaths(Path(work.toString(), "incoming"))
        val engine = ReceiveEngine(receives, descriptors, crypto, files, paths, config, store)
        return FileRetention(
            receives, descriptors, DefaultMessageRepository(db), engine, store,
            emptyFlow(), config,
        )
    }

    private suspend fun writeSource(dir: Path, name: String, bytes: ByteArray): Path {
        val p = Path(dir.toString(), name)
        files.openAppendWriter(p, null).use {
            it.write(bytes)
            it.flushAndSync()
        }
        return p
    }

    @Test
    fun copy_thenDeleteOriginal_stillServed() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-copy")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(
            descriptors, crypto, files, storeDir,
            TickClock(),
        )
        val original = writeSource(work, "photo.bin", ByteArray(100_000) { (it % 251).toByte() })
        val descriptor = store.importHeld(FileSource.LocalPath(original), "photo.bin", null, keepCopy = true)
        assertEquals(FileStorage.COPY, descriptor.storage)
        files.delete(original)
        val resolved = assertNotNull(descriptors.findById(descriptor.fileId))
        assertTrue(files.exists((resolved.source as FileSource.LocalPath).path))
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        val got = readExact(source, descriptor.fileId, 0, 4096)
        assertEquals(4096, got.size)
    }

    @Test
    fun reference_thenEditOriginal_marksSourceLost() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-ref")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store =
            DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(2_000_000) { (it * 7).toByte() }
        val original = writeSource(work, "orig.bin", bytes)
        val descriptor = store.importHeld(FileSource.LocalPath(original), "orig.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, descriptor.storage)
        // Edit one byte in the second block (block size is 1 MiB here).
        val editAt = 1_500_000L
        files.openAppendWriter(original, null).use { _ -> }
        RandomAccessFile(original.toString(), "rw").use { raf ->
            raf.seek(editAt)
            raf.write(0xFF)
        }
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        assertEquals(1, expectSourceLost(source, descriptor.fileId, editAt - 100, 4096))
        assertEquals(FileDescriptorStatus.SOURCE_LOST, assertNotNull(descriptors.findById(descriptor.fileId)).status)
    }

    @Test
    fun quotaEviction_removesOldestCopy_neverReferences() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-quota")
        val storeDir = Path(work.toString(), "store")
        val config = MutableStateFlow(
            OrchestratorConfig(
                storeQuotaBytes = 2_500_000L,
                autoDownloadMaxBytes = 0L
            )
        )
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val quota = quotaFor(db, store, work, storeDir, config)
        // Reference file: must survive quota pressure.
        val refPath = writeSource(work, "ref.bin", ByteArray(500_000) { 9 })
        val ref = store.importHeld(FileSource.LocalPath(refPath), "ref.bin", null, keepCopy = false)
        // Three 1 MB copies under a 2.5 MB quota: the first must be evicted.
        val copies = (0..2).map { i ->
            val p = writeSource(work, "c$i.bin", ByteArray(1_000_000) { (it + i).toByte() })
            store.importHeld(FileSource.LocalPath(p), "c$i.bin", null, keepCopy = true)
        }
        quota.enforceQuota()
        assertNull(descriptors.findById(copies[0].fileId), "oldest copy must be evicted")
        assertFalse(files.exists((copies[0].source as FileSource.LocalPath).path), "its bytes must be deleted")
        assertNotNull(descriptors.findById(copies[1].fileId))
        assertNotNull(descriptors.findById(copies[2].fileId))
        assertNotNull(descriptors.findById(ref.fileId), "references are never evicted")
        assertTrue(files.exists(refPath))
    }

    @Test
    fun lostCopy_reimportedWithoutCopy_becomesReference_andQuotaNeverDeletesTheOriginal() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-lostcopy")
        val storeDir = Path(work.toString(), "store")
        val config = MutableStateFlow(
            OrchestratorConfig(
                storeQuotaBytes = 1L,
                autoDownloadMaxBytes = 0L
            )
        )
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(2_000_000) { (it * 13).toByte() }
        val original = writeSource(work, "pic.bin", bytes)
        val copy = store.importHeld(FileSource.LocalPath(original), "pic.bin", null, keepCopy = true)
        // The store copy is lost: serving finds it gone.
        files.delete((copy.source as FileSource.LocalPath).path)
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        assertEquals(0, expectSourceLost(source, copy.fileId, 0, 4096))
        // Re-sent without keeping a copy: the user's file becomes the reference.
        val again = store.importHeld(FileSource.LocalPath(original), "pic.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, again.storage)
        assertEquals(original.toString(), (again.source as FileSource.LocalPath).path.toString())
        assertEquals(FileStorage.REFERENCE, descriptors.findById(copy.fileId)?.storage)
        quotaFor(db, store, work, storeDir, config).enforceQuota()
        assertTrue(files.exists(original), "quota must never delete the user's own file")
        val served = readExact(source, copy.fileId, 0, 4096)
        assertEquals(4096, served.size)
    }

    @Test
    fun lostCopy_reimportedWithCopy_restoresTheBytes() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-restore")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store =
            DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "doc.bin", ByteArray(1_500_000) { (it % 97).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "doc.bin", null, keepCopy = true)
        files.delete((copy.source as FileSource.LocalPath).path)
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        assertEquals(0, expectSourceLost(source, copy.fileId, 0, 4096))
        val again = store.importHeld(FileSource.LocalPath(original), "doc.bin", null, keepCopy = true)
        assertEquals(FileDescriptorStatus.HELD, again.status)
        assertTrue(files.exists((again.source as FileSource.LocalPath).path))
        check(readExact(source, copy.fileId, 0, 4096).size == 4096)
        assertEquals(listOf(copy.fileId.value), storeFileNames(storeDir))
    }

    @Test
    fun reimportHeldCopy_leavesNoTmp() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-dup")
        val storeDir = Path(work.toString(), "store")
        val store = DefaultFileStore(
            DefaultFileDescriptorStore(db),
            crypto,
            files,
            storeDir,
            TickClock(),
        )
        val original = writeSource(work, "a.bin", ByteArray(1_200_000) { (it % 31).toByte() })
        val first = store.importHeld(FileSource.LocalPath(original), "a.bin", null, keepCopy = true)
        val second = store.import(FileSource.LocalPath(original), "a.bin", null, keepCopy = true)
        check(second is ImportResult.Imported && !second.created)
        assertEquals(listOf(first.fileId.value), storeFileNames(storeDir))
    }

    @Test
    fun cancelledImport_deletesItsTmp() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-cancel")
        val storeDir = Path(work.toString(), "store")
        val firstRead = CompletableDeferred<Unit>()
        // The second read of the source never returns, like a slow disk mid-hash.
        val stalling = object : FileAccess by files {
            override suspend fun openReader(source: FileSource): PositionedHandle {
                val real = files.openReader(source)
                return object : PositionedHandle by real {
                    var reads = 0
                    override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int {
                        if (reads++ > 0) {
                            firstRead.complete(Unit)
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
        val store = DefaultFileStore(
            DefaultFileDescriptorStore(db),
            crypto,
            stalling,
            storeDir,
            TickClock(),
        )
        val original = writeSource(work, "big.bin", ByteArray(3_000_000) { (it % 211).toByte() })
        val job = launch(Dispatchers.Default) {
            store.import(FileSource.LocalPath(original), "big.bin", null, keepCopy = true)
        }
        firstRead.await()
        assertEquals(1, storeFileNames(storeDir).count { it.startsWith("tmp-") }, "the tmp exists mid-hash")
        job.cancelAndJoin()
        assertEquals(emptyList(), storeFileNames(storeDir), "cancel must delete the partial copy")
    }

    @Test
    fun missingSource_isUnreadable_andFullDisk_isNoSpace() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-refuse")
        val storeDir = Path(work.toString(), "store")
        val config = MutableStateFlow(OrchestratorConfig())
        val store = DefaultFileStore(DefaultFileDescriptorStore(db), crypto, files, storeDir, TickClock())
        val missing = Path(work.toString(), "gone.bin")
        assertEquals(
            ImportResult.SourceUnreadable,
            store.import(FileSource.LocalPath(missing), "gone.bin", null, keepCopy = true),
        )
        val full = object : FileAccess by files {
            override suspend fun freeSpaceBytes(directory: Path): Long = 1_000L
        }
        val fullStore = DefaultFileStore(DefaultFileDescriptorStore(db), crypto, full, storeDir, TickClock())
        val original = writeSource(work, "x.bin", ByteArray(1_000_000) { 1 })
        assertEquals(
            ImportResult.NoSpace,
            fullStore.import(FileSource.LocalPath(original), "x.bin", null, keepCopy = true),
        )
        assertEquals(emptyList(), storeFileNames(storeDir))
    }

    @Test
    fun midReadIoFailure_isUnreadable_andWriteFailurePropagates() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-io-failure")
        val storeDir = Path(work.toString(), "store")
        val original = writeSource(work, "a.bin", ByteArray(200_000) { (it % 37).toByte() })

        // A source whose second read fails: a read error is a typed import refusal.
        val readFailing = object : FileAccess by files {
            override suspend fun openReader(source: FileSource): PositionedHandle {
                val real = files.openReader(source)
                return object : PositionedHandle by real {
                    var reads = 0
                    override suspend fun readAt(offset: Long, buf: ByteArray, bufOffset: Int, length: Int): Int {
                        if (reads++ > 0) throw IOException("read failed")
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
        val readStore = DefaultFileStore(DefaultFileDescriptorStore(db), crypto, readFailing, storeDir, TickClock())
        assertEquals(
            ImportResult.SourceUnreadable,
            readStore.import(FileSource.LocalPath(original), "a.bin", null, keepCopy = true),
        )
        assertEquals(emptyList(), storeFileNames(storeDir), "the partial copy is deleted")

        // A write error is not a source refusal: it propagates.
        val writeFailing = object : FileAccess by files {
            override suspend fun openAppendWriter(path: Path, truncateToLength: Long?): AppendHandle {
                val real = files.openAppendWriter(path, truncateToLength)
                return object : AppendHandle by real {
                    override suspend fun write(bytes: ByteArray, offset: Int, length: Int) {
                        throw IOException("disk failed")
                    }
                }
            }
        }
        val writeStore = DefaultFileStore(DefaultFileDescriptorStore(db), crypto, writeFailing, storeDir, TickClock())
        assertFailsWith<IOException> {
            writeStore.import(FileSource.LocalPath(original), "a.bin", null, keepCopy = true)
        }
        assertEquals(emptyList(), storeFileNames(storeDir), "the partial copy is deleted")
    }

    @Test
    fun reimportSourceLost_servesAgain() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-relost")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store =
            DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(2_000_000) { (it * 7).toByte() }
        val original = writeSource(work, "orig.bin", bytes)
        val descriptor = store.importHeld(FileSource.LocalPath(original), "orig.bin", null, keepCopy = false)
        // Rot the reference to mark SOURCE_LOST.
        RandomAccessFile(original.toString(), "rw").use { raf ->
            raf.seek(1_500_000L)
            raf.write(0xFF)
        }
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        assertEquals(1, expectSourceLost(source, descriptor.fileId, 1_500_000L - 100, 4096))
        assertEquals(FileDescriptorStatus.SOURCE_LOST, descriptors.findById(descriptor.fileId)?.status)
        // Restore the original bytes and re-import: a matching hash goes back to HELD.
        files.delete(original)
        writeSource(work, "orig.bin", bytes)
        val again = store.importHeld(FileSource.LocalPath(original), "orig.bin", null, keepCopy = false)
        assertEquals(FileDescriptorStatus.HELD, again.status)
        assertEquals(descriptor.fileId, again.fileId)
        val served = readExact(source, descriptor.fileId, 1_500_000L - 100, 4096)
        assertEquals(bytes.copyOfRange(1_500_000 - 100, 1_500_000 - 100 + 4096).toList(), served.toList())
    }

    @Test
    fun importExistingReference_withKeepCopy_upgradesToCopy() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-upgrade")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store =
            DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(100_000) { (it % 251).toByte() }
        val original = writeSource(work, "up.bin", bytes)
        val ref = store.importHeld(FileSource.LocalPath(original), "up.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, ref.storage)
        val upgraded = store.importHeld(FileSource.LocalPath(original), "up.bin", null, keepCopy = true)
        assertEquals(ref.fileId, upgraded.fileId)
        assertEquals(FileStorage.COPY, upgraded.storage)
        assertTrue(
            files.exists((upgraded.source as FileSource.LocalPath).path),
            "upgraded copy must exist in the store"
        )
    }

    @Test
    fun adoptReceived_neitherPartNorFinal_isFalse() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-adopt-missing")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(50_000) { (it % 41).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        val manifest = manifestFor(bytes, blockSize, "missing.bin")

        assertFalse(
            store.adoptReceived(Path(work.toString(), "missing.bin.part"), manifest),
            "nothing to adopt: neither the .part nor the final file exists",
        )
        assertNull(descriptors.findById(manifest.fileId))
        assertNull(files.fileSize(Path(storeDir.toString(), manifest.fileId.value)))
    }

    @Test
    fun adoptReceived_movesPartIntoStore_andCompletesFromFinalAlone() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-adopt")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(300_000) { (it * 3).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        val manifest = manifestFor(bytes, blockSize, "received.bin")
        val part = Path(work.toString(), "${manifest.fileId.value}.part")
        files.openAppendWriter(part, null).use {
            it.write(bytes)
            it.flushAndSync()
        }

        assertTrue(store.adoptReceived(part, manifest))
        val final = Path(storeDir.toString(), manifest.fileId.value)
        assertFalse(files.exists(part), "the .part is renamed into the store")
        assertEquals(bytes.size.toLong(), files.fileSize(final))
        val descriptor = assertNotNull(descriptors.findById(manifest.fileId))
        assertEquals(FileStorage.COPY, descriptor.storage)
        assertEquals(FileDescriptorStatus.HELD, descriptor.status)
        assertEquals(FileSource.LocalPath(final), descriptor.source)
        assertEquals(manifest.totalBytes, descriptor.totalBytes)
        assertEquals(manifest.fileName, descriptor.fileName)

        // Crash repair is idempotent: a missing .part with the final file present completes.
        assertTrue(store.adoptReceived(part, manifest))
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(manifest.fileId)?.status)
    }

    @Test
    fun adoptReceived_overExistingDescriptor_keepsCreatedAt_andUpgradesReferenceToCopy() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-adopt-existing")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(200_000) { (it % 43).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        val manifest = manifestFor(bytes, blockSize, "up.bin")
        // The user's own file, held in place as a REFERENCE.
        val original = writeSource(work, "up.bin", bytes)
        val reference = store.importHeld(FileSource.LocalPath(original), "up.bin", null, keepCopy = false)
        assertEquals(manifest.fileId, reference.fileId)
        assertEquals(FileStorage.REFERENCE, reference.storage)

        // The same bytes arrive over the wire: adopting replaces the reference with a store COPY.
        val part = Path(work.toString(), "${manifest.fileId.value}.part")
        files.openAppendWriter(part, null).use {
            it.write(bytes)
            it.flushAndSync()
        }
        assertTrue(store.adoptReceived(part, manifest))

        val adopted = assertNotNull(descriptors.findById(manifest.fileId))
        assertEquals(FileStorage.COPY, adopted.storage)
        assertEquals(FileSource.LocalPath(Path(storeDir.toString(), manifest.fileId.value)), adopted.source)
        assertEquals(reference.createdAt, adopted.createdAt, "re-adoption keeps the first descriptor's creation time")
        assertTrue(adopted.lastAccessAt > reference.lastAccessAt, "the adoption records its own access")
        assertTrue(files.exists(original), "a REFERENCE's original is never touched")
    }

    @Test
    fun delete_copy_removesDescriptorAndBytes() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-delete-copy")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "bin.dat", ByteArray(120_000) { (it % 53).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "bin.dat", null, keepCopy = true)
        val copyPath = (copy.source as FileSource.LocalPath).path
        assertTrue(files.exists(copyPath))

        store.delete(copy.fileId)

        assertNull(descriptors.findById(copy.fileId), "the descriptor goes last, so a failed delete retries")
        assertFalse(files.exists(copyPath), "a copy's bytes are the store's to delete")
    }

    @Test
    fun delete_reference_neverDeletesTheOriginal() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-delete-ref")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "orig.dat", ByteArray(120_000) { (it % 59).toByte() })
        val reference = store.importHeld(FileSource.LocalPath(original), "orig.dat", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, reference.storage)

        store.delete(reference.fileId)

        assertNull(descriptors.findById(reference.fileId))
        assertTrue(files.exists(original), "the user's original is never deleted")
    }

    @Test
    fun delete_whenBytesDeleteFails_keepsRetryableSourceLostDescriptor_andARetryRemovesBoth() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDir("yapyap-store-delete-failure")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        var failing = true
        val failingFiles = object : FileAccess by files {
            override suspend fun delete(path: Path, mustExist: Boolean) {
                if (failing) throw IOException("delete failed")
                files.delete(path, mustExist)
            }
        }
        val store = DefaultFileStore(descriptors, crypto, failingFiles, storeDir, TickClock())
        val original = writeSource(work, "stuck.dat", ByteArray(120_000) { (it % 71).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "stuck.dat", null, keepCopy = true)
        val copyPath = (copy.source as FileSource.LocalPath).path
        assertTrue(files.exists(copyPath))

        assertFailsWith<IOException> { store.delete(copy.fileId) }

        // The descriptor goes SOURCE_LOST first, so the failed delete leaves a retryable row, not a
        // HELD one pointing at bytes that may be gone.
        val kept = assertNotNull(descriptors.findById(copy.fileId), "the descriptor is the retry marker")
        assertEquals(FileDescriptorStatus.SOURCE_LOST, kept.status)
        assertTrue(files.exists(copyPath), "the bytes were not removed")

        failing = false
        DefaultFileStore(descriptors, crypto, files, storeDir, TickClock()).delete(copy.fileId)

        assertNull(descriptors.findById(copy.fileId), "the retry removes the descriptor")
        assertFalse(files.exists(copyPath), "and the bytes")
    }

    private suspend fun manifestFor(bytes: ByteArray, blockSize: Int, fileName: String): FileManifest {
        val hashes = TestFileIds.blockHashesForBytes(crypto, bytes, blockSize)
        val fileId = FileIds.fileIdForBlocks(crypto, bytes.size.toLong(), blockSize, hashes)
        return FileManifest(
            fileId = fileId,
            totalBytes = bytes.size.toLong(),
            blockSize = blockSize,
            blockHashes = hashes,
            fileName = fileName,
            mimeType = null,
        )
    }

    /** Reads exactly [maxBytes] verified bytes from [offset], failing on EOF, loss or a missing stream. */
    private suspend fun readExact(
        source: DefaultFilePlaintextSource,
        fileId: FileId,
        offset: Long,
        maxBytes: Int,
    ): ByteArray {
        val stream = assertNotNull(source.open(fileId, offset), "expected a stream at $offset")
        try {
            val out = ByteArrayOutputStream()
            var remaining = maxBytes
            while (remaining > 0) {
                when (val r = stream.read(remaining)) {
                    is PlaintextRead.Bytes -> {
                        out.write(r.bytes)
                        remaining -= r.bytes.size
                    }

                    is PlaintextRead.Eof -> error("EOF after ${maxBytes - remaining} of $maxBytes bytes at $offset")
                    is PlaintextRead.SourceLost -> error("SourceLost(${r.blockIndex}) at $offset")
                }
            }
            return out.toByteArray()
        } finally {
            stream.close()
        }
    }

    /** Drains the stream until it reports loss, returning the lost block index. */
    private suspend fun expectSourceLost(
        source: DefaultFilePlaintextSource,
        fileId: FileId,
        offset: Long,
        maxBytes: Int,
    ): Int {
        val stream = assertNotNull(source.open(fileId, offset), "expected a stream at $offset")
        try {
            while (true) {
                when (val r = stream.read(maxBytes)) {
                    is PlaintextRead.Bytes -> continue
                    is PlaintextRead.Eof -> error("expected SourceLost but hit EOF at $offset")
                    is PlaintextRead.SourceLost -> return r.blockIndex
                }
            }
        } finally {
            stream.close()
        }
    }
}
