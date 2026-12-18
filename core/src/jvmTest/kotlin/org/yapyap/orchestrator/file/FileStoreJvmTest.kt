package org.yapyap.orchestrator.file

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.io.AppendHandle
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.orchestrator.file.io.PositionedHandle
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultMetadataRepository
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedRoom
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.blockSizeFor
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.file.port.PlaintextRead
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFileIds
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.importHeld
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
    private val tempDirs = TempDirs()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()

    private val crypto = DefaultCryptoProvider()
    private val files = NioFileAccess()

    private fun storeFileNames(storeDir: Path): List<String> =
        File(storeDir.toString()).list()?.sorted().orEmpty()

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
        val work = tempDirs.create("yapyap-store-copy")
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
        val resolved = assertNotNull(descriptors.findById(descriptor.manifest.fileId))
        assertTrue(files.exists((resolved.source as FileSource.LocalPath).path))
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        val got = readExact(source, descriptor.manifest.fileId, 0, 4096)
        assertEquals(4096, got.size)
    }

    @Test
    fun reference_thenEditOriginal_marksSourceLost() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-ref")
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
        assertEquals(1, expectSourceLost(source, descriptor.manifest.fileId, editAt - 100, 4096))
        assertEquals(
            FileDescriptorStatus.SOURCE_LOST,
            assertNotNull(descriptors.findById(descriptor.manifest.fileId)).status
        )
    }

    @Test
    fun markDeleted_copy_keepsTheMarkerAndRemovesItsBytes() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-mark-deleted-copy")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "gone.bin", ByteArray(120_000) { (it % 61).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "gone.bin", null, keepCopy = true)
        val copyPath = (copy.source as FileSource.LocalPath).path
        assertTrue(files.exists(copyPath))

        store.markDeleted(copy.manifest.fileId)

        val marker =
            assertNotNull(descriptors.findById(copy.manifest.fileId), "the descriptor stays as the delete marker")
        assertEquals(FileDescriptorStatus.DELETED, marker.status)
        assertEquals(copy.manifest.totalBytes, marker.manifest.totalBytes, "the metadata and block list are kept")
        assertEquals(copy.manifest.blockHashes.size, marker.manifest.blockHashes.size)
        assertFalse(files.exists(copyPath), "a copy's bytes are gone after a deliberate delete")
        assertEquals(listOf(copy.manifest.fileId), descriptors.deleted().map { it.manifest.fileId })
    }

    @Test
    fun markDeleted_reference_neverDeletesTheOriginal() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-mark-deleted-ref")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "mine.dat", ByteArray(120_000) { (it % 67).toByte() })
        val reference = store.importHeld(FileSource.LocalPath(original), "mine.dat", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, reference.storage)

        store.markDeleted(reference.manifest.fileId)

        assertEquals(FileDescriptorStatus.DELETED, descriptors.findById(reference.manifest.fileId)?.status)
        assertTrue(files.exists(original), "the user's original is never deleted")
    }

    @Test
    fun reimportDeletedDescriptor_reholdsIt() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-reimport-deleted")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(100_000) { (it % 71).toByte() }
        val original = writeSource(work, "again.bin", bytes)
        val deleted = store.importHeld(FileSource.LocalPath(original), "again.bin", null, keepCopy = false)
        store.markDeleted(deleted.manifest.fileId)
        assertEquals(FileDescriptorStatus.DELETED, descriptors.findById(deleted.manifest.fileId)?.status)

        // Sending the same bytes again re-holds the descriptor, exactly like a SOURCE_LOST one.
        val again = store.importHeld(FileSource.LocalPath(original), "again.bin", null, keepCopy = false)

        assertEquals(deleted.manifest.fileId, again.manifest.fileId)
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(deleted.manifest.fileId)?.status)
        assertTrue(descriptors.deleted().isEmpty())
    }

    @Test
    fun markDeleted_withoutDescriptor_isANoop() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-mark-deleted-missing")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, Path(work.toString(), "store"), TickClock())
        val unknown = FileId("ab".repeat(32))

        store.markDeleted(unknown)

        assertNull(descriptors.findById(unknown))
        assertTrue(descriptors.deleted().isEmpty())
    }

    @Test
    fun lostCopy_reimportedWithoutCopy_becomesReference_andItsOriginalIsKept() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-lostcopy")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(2_000_000) { (it * 13).toByte() }
        val original = writeSource(work, "pic.bin", bytes)
        val copy = store.importHeld(FileSource.LocalPath(original), "pic.bin", null, keepCopy = true)
        // The store copy is lost: serving finds it gone.
        files.delete((copy.source as FileSource.LocalPath).path)
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        assertEquals(0, expectSourceLost(source, copy.manifest.fileId, 0, 4096))
        // Re-sent without keeping a copy: the user's file becomes the reference.
        val again = store.importHeld(FileSource.LocalPath(original), "pic.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, again.storage)
        assertEquals(original.toString(), (again.source as FileSource.LocalPath).path.toString())
        assertEquals(FileStorage.REFERENCE, descriptors.findById(copy.manifest.fileId)?.storage)
        assertTrue(files.exists(original), "the user's own file is never deleted by the store")
        val served = readExact(source, copy.manifest.fileId, 0, 4096)
        assertEquals(4096, served.size)
    }

    @Test
    fun lostCopy_reimportedWithCopy_restoresTheBytes() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-restore")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store =
            DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "doc.bin", ByteArray(1_500_000) { (it % 97).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "doc.bin", null, keepCopy = true)
        files.delete((copy.source as FileSource.LocalPath).path)
        val source = DefaultFilePlaintextSource(descriptors, store, files, crypto)
        assertEquals(0, expectSourceLost(source, copy.manifest.fileId, 0, 4096))
        val again = store.importHeld(FileSource.LocalPath(original), "doc.bin", null, keepCopy = true)
        assertEquals(FileDescriptorStatus.HELD, again.status)
        assertTrue(files.exists((again.source as FileSource.LocalPath).path))
        check(readExact(source, copy.manifest.fileId, 0, 4096).size == 4096)
        assertEquals(listOf(copy.manifest.fileId.value), storeFileNames(storeDir))
    }

    @Test
    fun reimportHeldCopy_leavesNoTmp() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-dup")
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
        assertIs<ImportResult.Imported>(second)
        assertEquals(first.manifest.fileId, second.descriptor.manifest.fileId, "an already-held copy is returned as is")
        assertEquals(listOf(first.manifest.fileId.value), storeFileNames(storeDir))
    }

    @Test
    fun cancelledImport_deletesItsTmp() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-cancel")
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
        val work = tempDirs.create("yapyap-store-refuse")
        val storeDir = Path(work.toString(), "store")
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
        val work = tempDirs.create("yapyap-store-io-failure")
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
        val work = tempDirs.create("yapyap-store-relost")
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
        assertEquals(1, expectSourceLost(source, descriptor.manifest.fileId, 1_500_000L - 100, 4096))
        assertEquals(FileDescriptorStatus.SOURCE_LOST, descriptors.findById(descriptor.manifest.fileId)?.status)
        // Restore the original bytes and re-import: a matching hash goes back to HELD.
        files.delete(original)
        writeSource(work, "orig.bin", bytes)
        val again = store.importHeld(FileSource.LocalPath(original), "orig.bin", null, keepCopy = false)
        assertEquals(FileDescriptorStatus.HELD, again.status)
        assertEquals(descriptor.manifest.fileId, again.manifest.fileId)
        val served = readExact(source, descriptor.manifest.fileId, 1_500_000L - 100, 4096)
        assertEquals(bytes.copyOfRange(1_500_000 - 100, 1_500_000 - 100 + 4096).toList(), served.toList())
    }

    @Test
    fun importExistingReference_withKeepCopy_upgradesToCopy() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-upgrade")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store =
            DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(100_000) { (it % 251).toByte() }
        val original = writeSource(work, "up.bin", bytes)
        val ref = store.importHeld(FileSource.LocalPath(original), "up.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, ref.storage)
        val upgraded = store.importHeld(FileSource.LocalPath(original), "up.bin", null, keepCopy = true)
        assertEquals(ref.manifest.fileId, upgraded.manifest.fileId)
        assertEquals(FileStorage.COPY, upgraded.storage)
        assertTrue(
            files.exists((upgraded.source as FileSource.LocalPath).path),
            "upgraded copy must exist in the store"
        )
    }

    @Test
    fun adoptReceived_neitherPartNorFinal_isFalse() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-adopt-missing")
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
        val work = tempDirs.create("yapyap-store-adopt")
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
        assertEquals(manifest.totalBytes, descriptor.manifest.totalBytes)
        assertEquals(manifest.fileName, descriptor.manifest.fileName)

        // Crash repair is idempotent: a missing .part with the final file present completes.
        assertTrue(store.adoptReceived(part, manifest))
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(manifest.fileId)?.status)
    }

    @Test
    fun adoptReceived_overExistingDescriptor_keepsCreatedAt_andUpgradesReferenceToCopy() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-adopt-existing")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(200_000) { (it % 43).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        val manifest = manifestFor(bytes, blockSize, "up.bin")
        // The user's own file, held in place as a REFERENCE.
        val original = writeSource(work, "up.bin", bytes)
        val reference = store.importHeld(FileSource.LocalPath(original), "up.bin", null, keepCopy = false)
        assertEquals(manifest.fileId, reference.manifest.fileId)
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
        assertTrue(files.exists(original), "a REFERENCE's original is never touched")
    }

    @Test
    fun adoptReceived_onADeletedDescriptor_refuses_andClearDeletedThenAdoptSucceeds() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-adopt-deleted")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(200_000) { (it % 47).toByte() }
        val blockSize = blockSizeFor(bytes.size.toLong())
        val manifest = manifestFor(bytes, blockSize, "late.bin")
        val original = writeSource(work, "late.bin", bytes)
        val copy = store.importHeld(FileSource.LocalPath(original), "late.bin", null, keepCopy = true)
        assertEquals(manifest.fileId, copy.manifest.fileId)
        store.markDeleted(copy.manifest.fileId)
        assertEquals(FileDescriptorStatus.DELETED, descriptors.findById(copy.manifest.fileId)?.status)
        // A receive racing the user's delete left its .part behind.
        val part = Path(work.toString(), "${manifest.fileId.value}.part")
        files.openAppendWriter(part, null).use {
            it.write(bytes)
            it.flushAndSync()
        }

        assertFalse(store.adoptReceived(part, manifest), "a receive must not un-delete the file")
        assertEquals(
            FileDescriptorStatus.DELETED,
            descriptors.findById(copy.manifest.fileId)?.status,
            "adoption never re-holds a DELETED marker as HELD",
        )
        assertNull(
            files.fileSize(Path(storeDir.toString(), manifest.fileId.value)),
            "the deleted copy's bytes must not come back",
        )

        // The user's download click clears the marker; the same .part then adopts normally.
        store.clearDeleted(copy.manifest.fileId)
        assertNull(descriptors.findById(copy.manifest.fileId))

        assertTrue(store.adoptReceived(part, manifest))
        val adopted = assertNotNull(descriptors.findById(copy.manifest.fileId))
        assertEquals(FileDescriptorStatus.HELD, adopted.status)
        assertEquals(FileStorage.COPY, adopted.storage)
        assertFalse(files.exists(part), "the .part is renamed into the store")
    }

    @Test
    fun markSourceLost_onADeletedDescriptor_leavesItDeleted() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-lost-deleted")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "gone.bin", ByteArray(120_000) { (it % 73).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "gone.bin", null, keepCopy = true)
        store.markDeleted(copy.manifest.fileId)

        store.markSourceLost(copy.manifest.fileId)

        assertEquals(
            FileDescriptorStatus.DELETED,
            descriptors.findById(copy.manifest.fileId)?.status,
            "a DELETED marker must never turn back into merely missing",
        )
        assertEquals(listOf(copy.manifest.fileId), descriptors.deleted().map { it.manifest.fileId })
    }

    @Test
    fun delete_onADeletedDescriptor_isANoop_andClearDeletedRemovesMarkerAndBytes() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-delete-marker")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val bytes = ByteArray(120_000) { (it % 79).toByte() }
        val original = writeSource(work, "marker.bin", bytes)
        val copy = store.importHeld(FileSource.LocalPath(original), "marker.bin", null, keepCopy = true)
        val copyPath = (copy.source as FileSource.LocalPath).path
        store.markDeleted(copy.manifest.fileId)
        // A crash after the marker but before the bytes deletion left the copy behind.
        files.openAppendWriter(copyPath, null).use {
            it.write(bytes)
            it.flushAndSync()
        }

        store.delete(copy.manifest.fileId)

        assertEquals(
            FileDescriptorStatus.DELETED,
            descriptors.findById(copy.manifest.fileId)?.status,
            "a send release must not erase the user's delete marker",
        )
        assertTrue(files.exists(copyPath), "the no-op leaves the bytes for recovery to retry")

        store.clearDeleted(copy.manifest.fileId)

        assertNull(descriptors.findById(copy.manifest.fileId), "the user's download click removes the marker")
        assertFalse(files.exists(copyPath), "and the leftover copy bytes with it")
    }

    @Test
    fun delete_copy_removesDescriptorAndBytes() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-delete-copy")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "bin.dat", ByteArray(120_000) { (it % 53).toByte() })
        val copy = store.importHeld(FileSource.LocalPath(original), "bin.dat", null, keepCopy = true)
        val copyPath = (copy.source as FileSource.LocalPath).path
        assertTrue(files.exists(copyPath))

        store.delete(copy.manifest.fileId)

        assertNull(descriptors.findById(copy.manifest.fileId), "the descriptor goes last, so a failed delete retries")
        assertFalse(files.exists(copyPath), "a copy's bytes are the store's to delete")
    }

    @Test
    fun delete_reference_neverDeletesTheOriginal() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-delete-ref")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "orig.dat", ByteArray(120_000) { (it % 59).toByte() })
        val reference = store.importHeld(FileSource.LocalPath(original), "orig.dat", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, reference.storage)

        store.delete(reference.manifest.fileId)

        assertNull(descriptors.findById(reference.manifest.fileId))
        assertTrue(files.exists(original), "the user's original is never deleted")
    }

    @Test
    fun delete_whenBytesDeleteFails_keepsRetryableSourceLostDescriptor_andARetryRemovesBoth() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-delete-failure")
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

        assertFailsWith<IOException> { store.delete(copy.manifest.fileId) }

        // The descriptor goes SOURCE_LOST first, so the failed delete leaves a retryable row, not a
        // HELD one pointing at bytes that may be gone.
        val kept = assertNotNull(descriptors.findById(copy.manifest.fileId), "the descriptor is the retry marker")
        assertEquals(FileDescriptorStatus.SOURCE_LOST, kept.status)
        assertTrue(files.exists(copyPath), "the bytes were not removed")

        failing = false
        DefaultFileStore(descriptors, crypto, files, storeDir, TickClock()).delete(copy.manifest.fileId)

        assertNull(descriptors.findById(copy.manifest.fileId), "the retry removes the descriptor")
        assertFalse(files.exists(copyPath), "and the bytes")
    }

    @Test
    fun deleteOrphanCopies_removesOnlyDescriptorlessFileIdNames() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-orphans")
        val storeDir = Path(work.toString(), "store")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, storeDir, TickClock())
        val original = writeSource(work, "kept.bin", ByteArray(2_000) { (it % 251).toByte() })
        val kept = store.importHeld(FileSource.LocalPath(original), "kept.bin", null, keepCopy = true)
        // A crash between the import's move and its row leaves a copy no descriptor knows.
        val orphan = FileId("ab".repeat(32))
        writeSource(storeDir, orphan.value, ByteArray(16) { 1 })
        // Not a fileId name: the store never writes one, so the sweep leaves it alone.
        writeSource(storeDir, "kept.bin", ByteArray(8) { 2 })

        store.deleteOrphanCopies()

        val names = storeFileNames(storeDir)
        assertTrue(kept.manifest.fileId.value in names, "a referenced copy survives")
        assertFalse(orphan.value in names, "a descriptor-less copy is deleted")
        assertTrue("kept.bin" in names, "a name the store never writes is not the sweep's business")
    }

    @Test
    fun unreferenced_keepsDescriptorNamedOnlyByMediaRef() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-media")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, Path(work.toString(), "store"), TickClock())
        val avatar = store.importHeld(
            FileSource.LocalPath(writeSource(work, "avatar.bin", ByteArray(10) { 1 })),
            "avatar.bin",
            null,
            keepCopy = true,
        )
        val loose = store.importHeld(
            FileSource.LocalPath(writeSource(work, "loose.bin", ByteArray(10) { 2 })),
            "loose.bin",
            null,
            keepCopy = true,
        )
        val account = MetadataSubject.Account(FixtureAccountId)
        DefaultMetadataRepository(db).replace(
            subject = account,
            scopeRoom = RoomId.GLOBAL,
            entries = emptyList(),
            media = listOf(
                StoredMediaRef(
                    account,
                    RoomId.GLOBAL,
                    "avatar",
                    MediaRef(avatar.manifest.fileId, "image/png", 10L, null)
                ),
            ),
        )

        assertEquals(listOf(loose.manifest.fileId), descriptors.unreferenced().map { it.manifest.fileId })
        assertTrue(descriptors.isReferenced(avatar.manifest.fileId))
        assertFalse(descriptors.isReferenced(loose.manifest.fileId))
    }

    @Test
    fun isReferenced_trueForMessageAttachment_falseForLooseFile() = runTest {
        val db = openMemoryDatabase().database
        val work = tempDirs.create("yapyap-store-attached")
        val descriptors = DefaultFileDescriptorStore(db)
        val store = DefaultFileStore(descriptors, crypto, files, Path(work.toString(), "store"), TickClock())
        val attached = store.importHeld(
            FileSource.LocalPath(writeSource(work, "attached.bin", ByteArray(10) { 1 })),
            "attached.bin",
            null,
            keepCopy = true,
        )
        val loose = store.importHeld(
            FileSource.LocalPath(writeSource(work, "loose.bin", ByteArray(10) { 2 })),
            "loose.bin",
            null,
            keepCopy = true,
        )
        val room = RoomId(Uuid.random())
        seedRoom(db, room)
        DefaultMessageRepository(db).insert(
            DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = room,
                senderAccountId = FixtureAccountId,
                authorDeviceId = FixtureDevicePeerId,
                prevIds = emptyList(),
                createdAt = epochSeconds(1L),
                text = "see attached",
                attachments = listOf(
                    MessageAttachment(
                        fileId = attached.manifest.fileId,
                        fileName = "attached.bin",
                        mimeType = null,
                        totalBytes = 10L,
                    ),
                ),
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )

        assertTrue(descriptors.isReferenced(attached.manifest.fileId))
        assertFalse(descriptors.isReferenced(loose.manifest.fileId))
        assertEquals(listOf(loose.manifest.fileId), descriptors.unreferenced().map { it.manifest.fileId })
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
