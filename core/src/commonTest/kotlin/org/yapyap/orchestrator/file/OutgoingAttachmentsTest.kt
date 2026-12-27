package org.yapyap.orchestrator.file

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MAX_FILE_NAME_BYTES
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.envelopes.MessageAttachment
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

/** The real descriptor store, noting what imports wrote and running [onFind] before a lookup. */
private class WatchedDescriptorStore(
    private val real: FileDescriptorStore,
) : FileDescriptorStore by real {
    val imported = mutableSetOf<FileId>()
    var unreferencedCalls = 0
    var onFind: suspend (FileId) -> Unit = {}

    override suspend fun findById(fileId: FileId): FileDescriptor? {
        onFind(fileId)
        return real.findById(fileId)
    }

    override suspend fun unreferenced(): List<FileDescriptor> {
        unreferencedCalls++
        return real.unreferenced()
    }

    override suspend fun upsert(descriptor: FileDescriptor) {
        imported += descriptor.manifest.fileId
        real.upsert(descriptor)
    }
}

/**
 * The real file store, counting startup-pass [cleanTmp] runs and [delete] calls, which a test can hold or fail.
 * [onImport], when set, answers an import instead of the store.
 */
private class WatchedFileStore(
    private val real: FileStore,
) : FileStore by real {
    var cleanTmpCalls = 0
    var onCleanTmp: suspend () -> Unit = {}
    var deleteCalls = 0
    var deleteFailure: Exception? = null
    var onImport: (suspend (onBytes: (Long) -> Unit) -> FileDescriptor)? = null

    override suspend fun import(
        source: FileSource,
        fileName: String,
        mimeType: String?,
        keepCopy: Boolean,
        onBytes: (Long) -> Unit,
    ): ImportResult = onImport?.let { ImportResult.Imported(it(onBytes)) }
        ?: real.import(source, fileName, mimeType, keepCopy, onBytes)

    override suspend fun cleanTmp() {
        cleanTmpCalls++
        onCleanTmp()
        real.cleanTmp()
    }

    override suspend fun delete(fileId: FileId) {
        deleteCalls++
        deleteFailure?.let { throw it }
        real.delete(fileId)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OutgoingAttachmentsTest {
    private val world = FileWorld()
    private val files = world.files
    private val descriptors = WatchedDescriptorStore(world.stores.fileDescriptors)
    private val store = WatchedFileStore(world.fileStore(descriptors = descriptors))
    private val svc = service()

    @AfterTest
    fun closeWorld() = world.close()

    /** Another instance is the next start of the app: the same store and descriptors, no pins. */
    private fun service() = DefaultOutgoingAttachments(store, descriptors, files, world.carrier, world.config)

    private fun sequentialImports() {
        world.config.value = OrchestratorConfig(maxConcurrentImports = 1)
    }

    private fun writeSource(name: String, size: Int, seed: Int = 0): Path =
        world.source(name, ByteArray(size) { ((it + seed) % 251).toByte() })

    private fun picked(path: Path) = PickedFile(path.name, null, FileSource.LocalPath(path), keepCopy = true)

    private suspend fun prepare(vararg paths: Path): List<MessageAttachment> =
        svc.prepare(paths.map { picked(it) }) { _, _, _ -> }.prepared()

    private fun storeFileNames(): List<String> = TestFiles.names(world.storeDir)

    private suspend fun assertNoDescriptorSurvives() {
        assertTrue(
            descriptors.imported.isNotEmpty() && descriptors.imported.none { descriptors.findById(it) != null },
            "no descriptor survives: ${descriptors.imported}",
        )
    }

    /** A message referencing [attachments] lands, as the DAG append of a successful send does. */
    private suspend fun land(attachments: List<MessageAttachment>) {
        world.chat.store(world.chat.text(attachments = attachments))
    }

    private fun attachmentOf(descriptor: FileDescriptor) = MessageAttachment(
        fileId = descriptor.manifest.fileId,
        fileName = descriptor.manifest.fileName,
        mimeType = descriptor.manifest.mimeType,
        totalBytes = descriptor.manifest.totalBytes,
    )

    /** The second read of the file named [name] never returns; [reached] completes when it starts. */
    private fun stallSecondRead(name: String, reached: CompletableDeferred<Unit>) {
        files.onRead = { source, offset ->
            if ((source as FileSource.LocalPath).path.name == name && offset > 0) {
                reached.complete(Unit)
                awaitCancellation()
            }
        }
    }

    /**
     * Cancels a prepare of [paths] once [reached] completes, running [whileCancelling] before the job is joined, and
     * checks that the cancellation reached the caller.
     */
    private suspend fun TestScope.cancelPrepareAt(
        reached: CompletableDeferred<Unit>,
        vararg paths: Path,
        atCancel: suspend () -> Unit = {},
        whileCancelling: () -> Unit = {},
    ) {
        var cancellation: Throwable? = null
        val job = backgroundScope.launch {
            try {
                prepare(*paths)
            } catch (e: CancellationException) {
                cancellation = e
                throw e
            }
        }
        reached.await()
        atCancel()
        job.cancel()
        whileCancelling()
        job.join()
        assertTrue(job.isCancelled)
        assertIs<CancellationException>(cancellation, "the cancellation surfaces to the caller")
    }

    /**
     * Holds every import of a six-file send at its first step and checks that only [cap] got that far, then lets
     * them finish.
     */
    private suspend fun TestScope.assertImportsAtATime(cap: Int) {
        val sources = (0 until 6).map { writeSource("f$it.bin", 200_000, seed = it) }
        // The startup pass does real IO: run it first, so nothing but the cap holds an import back below.
        svc.prepare(emptyList()) { _, _, _ -> }
        var entered = 0
        val gate = CompletableDeferred<Unit>()
        val realSize = files.sourceSize
        files.sourceSize = { source ->
            entered++
            gate.await()
            realSize(source)
        }
        var results = emptyList<MessageAttachment>()
        val job = launch { results = prepare(*sources.toTypedArray()) }
        runCurrent()
        assertEquals(cap, entered, "imports under way at once")

        gate.complete(Unit)
        job.join()

        assertEquals(6, results.size)
        assertTrue(files.maxOpenReaders <= cap, "never more than $cap sources open: ${files.maxOpenReaders}")
        assertEquals(0, files.openReaders, "every reader is closed")
    }

    /** The attachments of a prepare result, asserting every file was prepared. */
    private fun List<PrepareResult>.prepared(): List<MessageAttachment> =
        map { assertIs<PrepareResult.Prepared>(it).attachment }

    /** The refusal of a one-file prepare that was refused. */
    private fun List<PrepareResult>.singleRefusal(): SendRefusal =
        assertIs<PrepareResult.Refused>(single()).refusal

    @Test
    fun unreadableSource_isFileUnreadableNotException() = runTest {
        val result = svc.prepare(
            listOf(PickedFile("nope.bin", null, FileSource.LocalPath(Path("/no/such/file.bin")), keepCopy = true)),
            onProgress = { _, _, _ -> },
        )
        assertEquals(SendRefusal.FileUnreadable, result.singleRefusal())
    }

    /**
     * A file another send released between our import and our pin is imported again; when that
     * also races, the bytes are readable, so the refusal is [SendRefusal.SendFailed], not a
     * misreported [SendRefusal.FileUnreadable].
     */
    @Test
    fun importThatRacesThePinTwice_isSendFailed_notFileUnreadable() = runTest {
        val source = writeSource("raced.bin", 1_000)
        var imports = 0
        // Each import answers with a descriptor the store no longer holds: another send's release deleted it.
        store.onImport = { onBytes ->
            imports++
            onBytes(1_000)
            val manifest = world.unhashedManifest(FileId(imports.toString().repeat(64)))
            world.descriptor(manifest, source = FileSource.LocalPath(source))
        }

        val result = svc.prepare(listOf(picked(source))) { _, _, _ -> }

        assertEquals(SendRefusal.SendFailed, result.singleRefusal())
        assertEquals(2, imports, "the import is retried once after the race")
    }

    /**
     * A refusal is per file: the files that prepared are returned pinned and the refused one is
     * reported, so the caller can append a partial message or release what it holds.
     */
    @Test
    fun refusalPartWay_keepsThePreparedFile_andReportsTheRefusal() = runTest {
        // Sequential imports: the first file must finish hashing before the second is sized.
        sequentialImports()
        val first = writeSource("first.bin", 2_000_000)
        val gone = writeSource("gone.bin", 1_000)
        // Sized at the start, deleted while the first file hashes: the second import finds it unreadable.
        files.onOpenReader = { source ->
            if ((source as FileSource.LocalPath).path.name == "first.bin") files.delete(gone)
        }
        val result = svc.prepare(listOf(picked(first), picked(gone)), onProgress = { _, _, _ -> })

        assertEquals(2, result.size, "one result per file, in input order")
        val prepared = assertIs<PrepareResult.Prepared>(result[0]).attachment
        assertEquals("first.bin", prepared.fileName)
        assertEquals(SendRefusal.FileUnreadable, assertIs<PrepareResult.Refused>(result[1]).refusal)
        assertNotNull(descriptors.findById(prepared.fileId), "the prepared file stays pinned for the caller")
        assertEquals(listOf(prepared.fileId.value), storeFileNames())

        // The caller releases it when nothing lands.
        svc.release(listOf(prepared))
        assertEquals(emptyList(), storeFileNames(), "the prepared copy is released with the send")
        assertNoDescriptorSurvives()
    }

    /**
     * (Step 6, cancellation cleanup) The first file is already prepared and pinned when the second
     * file's import is cancelled: every prepared pin must be released and the cancellation must
     * reach the caller.
     */
    @Test
    fun cancelMidHash_leavesNoCopy_ofEitherFile() = runTest {
        // Sequential imports: the first file's copy exists before the second starts hashing.
        sequentialImports()
        val secondRead = CompletableDeferred<Unit>()
        stallSecondRead("second.bin", secondRead)
        val first = writeSource("first.bin", 1_500_000)
        val second = writeSource("second.bin", 3_000_000)

        cancelPrepareAt(
            secondRead,
            first,
            second,
            atCancel = { assertEquals(2, storeFileNames().size, "first copy and second tmp exist mid-hash") },
        )

        assertEquals(emptyList(), storeFileNames(), "cancel must leave no copy")
        assertNoDescriptorSurvives()
    }

    /**
     * (Step 6 regression) The cancellation lands while the child is inside the non-cancellable pin
     * block, before it can record or return the attachment. The release must join every child
     * before it snapshots what was pinned, or the pin is lost and the copy stays forever.
     */
    @Test
    fun cancelWhilePinned_beforeTheChildCompletes_releasesTheCopy() = runTest {
        val parked = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        // The import looks the descriptor up once; the pin check is the second lookup and runs after the pin.
        var lookups = 0
        descriptors.onFind = {
            if (++lookups == 2) {
                parked.complete(Unit)
                releaseLookup.await()
            }
        }
        val source = writeSource("gated.bin", 200_000)

        // The child can neither record the attachment nor return when the cancel lands.
        cancelPrepareAt(
            parked,
            source,
            atCancel = { assertEquals(1, descriptors.imported.size, "the descriptor exists and its file is pinned") },
            whileCancelling = { releaseLookup.complete(Unit) },
        )

        assertEquals(emptyList(), storeFileNames(), "no copy is left behind by the cancel")
        assertNoDescriptorSurvives()
    }

    @Test
    fun failedDeleteDuringRelease_leavesTheDescriptor_forTheNextStartupPass() = runTest {
        val prepared = prepare(writeSource("first.bin", 1_000_000)).single()
        store.deleteFailure = IOException("copy is undeletable")

        svc.release(listOf(prepared))

        assertEquals(1, store.deleteCalls, "the release tried to delete the copy")
        assertNotNull(descriptors.findById(prepared.fileId), "a failed delete leaves the descriptor")
        assertEquals(listOf(prepared.fileId.value), storeFileNames(), "and its bytes")
        // The next start's pass retries the delete: the descriptor really was left for it.
        store.deleteFailure = null
        val after = writeSource("after.bin", 300_000)
        val nextSend = service().prepare(listOf(picked(after))) { _, _, _ -> }.prepared().single()

        assertNull(descriptors.findById(prepared.fileId), "the next startup pass deletes the leftover")
        assertEquals(listOf(nextSend.fileId.value), storeFileNames())
    }

    @Test
    fun failedDeleteDuringCancelledPrepare_keepsCancellation() = runTest {
        // Sequential imports: the first file's copy exists before the second starts hashing.
        sequentialImports()
        val secondRead = CompletableDeferred<Unit>()
        stallSecondRead("second.bin", secondRead)
        val first = writeSource("first.bin", 1_500_000)
        val second = writeSource("second.bin", 3_000_000)
        store.deleteFailure = IOException("copy is undeletable")

        // The cancel still surfaces, not the failed delete.
        cancelPrepareAt(secondRead, first, second)

        assertEquals(1, store.deleteCalls, "the cancel released the first file's copy")
        val leftover = descriptors.imported.single()
        assertNotNull(descriptors.findById(leftover), "a failed delete leaves the descriptor")
        assertEquals(listOf(leftover.value), storeFileNames(), "and its bytes")
    }

    @Test
    fun importRetry_progressNeverExceedsTheFileTotal_andEndsAtIt() = runTest {
        val total = 300_000L
        val source = writeSource("raced.bin", total.toInt())
        val descriptor = world.descriptor(
            world.unhashedManifest(FileId("2".repeat(64)), total),
            source = FileSource.LocalPath(source),
        )
        var imports = 0
        store.onImport = { onBytes ->
            // Gone when the first pin looks, there on the retry: a concurrent release and re-import.
            if (++imports == 2) descriptors.upsert(descriptor)
            // The retried copy hashes the same bytes again, as a real import does.
            var reported = 0L
            while (reported < total) {
                val chunk = minOf(128L * 1024, total - reported)
                onBytes(chunk)
                reported += chunk
            }
            descriptor
        }
        val progress = mutableListOf<Triple<Int, Long, Long>>()

        val result = svc.prepare(listOf(picked(source))) { index, hashed, reportedTotal ->
            progress += Triple(index, hashed, reportedTotal)
        }

        assertEquals(1, result.prepared().size)
        assertEquals(2, imports, "the vanished descriptor forces one retry")
        assertTrue(progress.isNotEmpty(), "the retried import reported progress too")
        assertTrue(
            progress.all { (index, hashed, reportedTotal) ->
                index == 0 && reportedTotal == total && hashed in 0..reportedTotal
            },
            "progress never runs past the file total: $progress",
        )
        assertEquals(2, progress.count { it.second == total }, "each attempt ends at the total: $progress")
        assertEquals(total, progress.last().second)
        assertEquals(total, progress.last().third)
    }

    @Test
    fun progress_isPerByte_andReleaseDropsTheCopies() = runTest {
        val a = writeSource("a.bin", 3_000_000)
        val b = writeSource("b.bin", 1_000_000)
        val progress = mutableListOf<Triple<Int, Long, Long>>()
        val result = svc.prepare(listOf(picked(a), picked(b))) { index, hashed, total ->
            progress += Triple(index, hashed, total)
        }
        val attachments = result.prepared()
        assertEquals(2, attachments.size)
        assertTrue(progress.size > 20, "progress must move while a file hashes, got ${progress.size} updates")
        // Every update names its own file; each file's own progress only grows, to its own total.
        for (index in 0..1) {
            val own = progress.filter { it.first == index }
            assertTrue(own.isNotEmpty(), "file $index reports progress")
            assertEquals(own.sortedBy { it.second }, own, "file $index progress never goes back")
            assertEquals(attachments[index].totalBytes, own.last().third, "file $index reports its own total")
            assertEquals(attachments[index].totalBytes, own.last().second)
        }
        for (attachment in attachments) {
            assertNotNull(descriptors.findById(attachment.fileId), "a prepared copy is held")
        }
        assertEquals(attachments.map { it.fileId.value }.toSet(), storeFileNames().toSet())
        // The pin count is per file and balanced: one release drops exactly what prepare pinned.
        svc.release(attachments)
        for (attachment in attachments) {
            assertNull(descriptors.findById(attachment.fileId), "the release removes the pinned copy")
        }
        assertEquals(emptyList(), storeFileNames())
    }

    @Test
    fun prepare_runsAtMostMaxConcurrentImportsAtATime() = runTest {
        // The default cap.
        assertImportsAtATime(2)
    }

    @Test
    fun prepare_sameBytesPickedTwice_bothArePrepared() = runTest {
        world.config.value = OrchestratorConfig(maxConcurrentImports = 2)
        val sources = listOf("a.bin", "b.bin").map { writeSource(it, 200_000) }
        // As Windows may, refuse to move onto a file that is there or being moved there. The first move is held until
        // both imports have hashed, so they place the same bytes at once.
        val bothHashed = CompletableDeferred<Unit>()
        files.afterSync = { if (files.syncs == 2) bothHashed.complete(Unit) }
        val targets = mutableSetOf<Path>()
        files.onMove = { _, target ->
            if (!targets.add(target)) throw IOException("Access denied: $target")
            bothHashed.await()
        }

        assertEquals(2, prepare(*sources.toTypedArray()).size)

        assertEquals(1, storeFileNames().size, "one copy, and nothing partial left behind")
    }

    @Test
    fun prepare_honoursAConfiguredImportCap() = runTest {
        sequentialImports()
        assertImportsAtATime(1)
    }

    /**
     * The descriptor's stored name and MIME type travel on the wire, not the pick's: a re-send of
     * the same bytes keeps the first import's metadata. That is why the messaging service
     * re-checks the real encoded size after `prepare`, not only the picked-metadata estimate.
     */
    @Test
    fun prepare_theStoredDescriptorOwnsTheNameAndMimeType_notThePick() = runTest {
        val source = writeSource("short.bin", 200_000)
        val first = svc.prepare(
            listOf(PickedFile("short.bin", null, FileSource.LocalPath(source), keepCopy = true)),
        ) { _, _, _ -> }.prepared().single()
        val again = svc.prepare(
            listOf(
                PickedFile(
                    "a-much-longer-picked-name-for-the-same-bytes.bin",
                    "application/x-a-much-longer-type",
                    FileSource.LocalPath(source),
                    keepCopy = true,
                ),
            ),
        ) { _, _, _ -> }.prepared().single()

        assertEquals(first.fileId, again.fileId, "the same bytes are the same file")
        assertEquals("short.bin", again.fileName, "the stored descriptor owns the name on the wire")
        assertNull(again.mimeType, "and the MIME type the first import stored")
        assertTrue(
            again.encodedSize() < MessageAttachment.encodedSizeFor(
                "a-much-longer-picked-name-for-the-same-bytes.bin",
                "application/x-a-much-longer-type",
                hasPixelSize = false,
            ),
            "the picked metadata would have estimated more bytes than the stored one encodes",
        )
        svc.release(listOf(first, again))
    }

    @Test
    fun release_afterFailedAppend_keepsAReferencedFile_andDeletesTheRest() = runTest {
        val older = writeSource("older.bin", 1_000_000)
        val olderSend = prepare(older)
        // The first message landed: its attachment references the file from now on.
        land(olderSend)
        svc.confirm(olderSend)
        val fresh = writeSource("fresh.bin", 1_200_000)
        val send = prepare(older, fresh)
        svc.release(send)
        val (olderId, freshId) = send.map { it.fileId }
        assertTrue(descriptors.findById(olderId) != null, "a message references the copy, so it stays")
        assertNull(descriptors.findById(freshId))
        assertEquals(listOf(olderId.value), storeFileNames())
    }

    @Test
    fun start_runsTheStartupPass_cleansTmpAndUnreferencedDescriptors() = runTest {
        files.createDirectories(world.storeDir)
        val tmp = Path(world.storeDir, "tmp-crashed-send")
        TestFiles.write(tmp, ByteArray(10))
        // A crash between import and append leaves the descriptor with no message.
        val orphan = store.importHeld(
            FileSource.LocalPath(writeSource("orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val kept = store.importHeld(
            FileSource.LocalPath(writeSource("kept.bin", 90_000)), "kept.bin", null, keepCopy = true,
        )
        land(listOf(attachmentOf(kept)))

        // start() launches the pass; waiting for that child proves the launched pass ran to the end.
        coroutineScope { svc.start(this) }

        assertFalse(files.exists(tmp), "a killed send's partial copy is cleaned on start")
        assertNull(descriptors.findById(orphan.manifest.fileId), "a descriptor no message references is deleted")
        assertNotNull(descriptors.findById(kept.manifest.fileId), "a referenced descriptor survives")
        assertEquals(listOf(kept.manifest.fileId.value), storeFileNames())
    }

    @Test
    fun prepare_waitsForTheStartupPass_beforeItReturns() = runTest {
        // Seeded before any send: what a crash between import and append leaves behind.
        val orphan = store.importHeld(
            FileSource.LocalPath(writeSource("orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val kept = store.importHeld(
            FileSource.LocalPath(writeSource("referenced.bin", 90_000)),
            "referenced.bin",
            null,
            keepCopy = true,
        )
        land(listOf(attachmentOf(kept)))
        val source = writeSource("new.bin", 500_000)

        val send = prepare(source)

        assertNull(descriptors.findById(orphan.manifest.fileId), "prepare ran the startup pass before returning")
        assertNotNull(descriptors.findById(kept.manifest.fileId), "the message's file survives the pass")
        assertNotNull(descriptors.findById(send.single().fileId), "the new send's copy is held")
    }

    @Test
    fun cancelledStartupPass_isRetriedByTheNextPrepare() = runTest {
        // What a crash between import and append leaves behind: only the pass can delete it.
        val orphan = store.importHeld(
            FileSource.LocalPath(writeSource("orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val source = writeSource("new.bin", 200_000)

        val stall = CompletableDeferred<Unit>()
        store.onCleanTmp = { stall.await() }
        val job = launch { svc.prepare(listOf(picked(source))) { _, _, _ -> } }
        runCurrent()
        assertEquals(1, store.cleanTmpCalls, "the first prepare runs the pass into cleanTmp")
        assertNotNull(descriptors.findById(orphan.manifest.fileId), "the cancelled pass never reached the orphans")

        job.cancelAndJoin()
        store.onCleanTmp = {}

        val second = svc.prepare(listOf(picked(source))) { _, _, _ -> }

        assertEquals(1, second.prepared().size)
        assertEquals(2, store.cleanTmpCalls, "the cancelled pass must not have closed the gate")
        assertNull(descriptors.findById(orphan.manifest.fileId), "the retried pass deletes the orphan")
    }

    @Test
    fun startupPass_itemFailure_stillCompletesTheGate() = runTest {
        val orphan = store.importHeld(
            FileSource.LocalPath(writeSource("orphan.bin", 100_000)), "orphan.bin", null, keepCopy = true,
        )
        val source = writeSource("new.bin", 200_000)
        store.onCleanTmp = { throw IOException("store dir is unreadable") }

        val first = prepare(source)
        assertEquals(1, store.cleanTmpCalls, "a failing cleanTmp does not stop the send")
        assertNull(descriptors.findById(orphan.manifest.fileId), "a failing item does not skip the orphan delete")

        assertTrue(first.isNotEmpty(), "the send still prepares its attachment")
        assertEquals(1, prepare(source).size)
        assertEquals(1, store.cleanTmpCalls, "the failed item still completed the gate")
        assertEquals(1, descriptors.unreferencedCalls, "the pass is not queried again once the gate closed")
    }

    @Test
    fun twoSendsOfOneFile_theFailedOneNeverDeletesWhatTheOtherNeeds() = runTest {
        val source = writeSource("shared.bin", 1_000_000)
        // A creates the copy; B imports the same bytes while A is still on its way to the DAG.
        val a = prepare(source)
        val b = prepare(source)
        val fileId = a.single().fileId
        assertEquals(fileId, b.single().fileId)
        // A's append fails: B still holds a pin, so the copy stays.
        svc.release(a)
        assertTrue(descriptors.findById(fileId) != null, "B's pin keeps the file after A's release")
        assertEquals(listOf(fileId.value), storeFileNames())
        // B is the last unpin and no message references the file: descriptor and bytes go.
        svc.release(b)
        assertNull(descriptors.findById(fileId))
        assertEquals(emptyList(), storeFileNames())
    }

    @Test
    fun confirm_keepsTheDescriptor_nowThatTheMessageReferencesIt() = runTest {
        val source = writeSource("sent.bin", 500_000)
        val send = prepare(source)
        val fileId = send.single().fileId
        land(send)

        svc.confirm(send)

        assertNotNull(descriptors.findById(fileId), "confirm only unpins: the message's reference keeps the file")
        assertEquals(listOf(fileId.value), storeFileNames())

        // The pin is gone: without the reference, the next send's release is the last one and sweeps the file.
        world.chat.execute("DELETE FROM message_attachments")
        svc.release(prepare(source))
        assertNull(descriptors.findById(fileId))
        assertEquals(emptyList(), storeFileNames())
    }

    @Test
    fun startPushes_reachesEveryFileMemberPairConcurrently() = runTest {
        val gate = CompletableDeferred<Unit>()
        world.carrier.onPush = { _, _ -> gate.await() }
        val a = writeSource("a.bin", 1_000)
        val b = writeSource("b.bin", 2_000)
        val ready = prepare(a, b)
        val members = listOf(AccountId("member-1"), AccountId("member-2"), AccountId("member-3"))
        val expected = ready.flatMap { attachment -> members.map { attachment.fileId to it } }

        val job = launch { svc.startPushes(ready.map { it.fileId }, members) }
        runCurrent()

        // A serial loop would have only the first pair waiting on the gate here.
        assertEquals(
            expected.toSet(),
            world.carrier.pushes.toSet(),
            "every (file, member) pair starts before any push finishes: ${world.carrier.pushes}",
        )
        assertEquals(expected.size, world.carrier.pushes.size, "each pair is pushed exactly once")
        gate.complete(Unit)
        job.join()
    }

    @Test
    fun failingPush_returnsNormally_andTheOtherPairsStillStart() = runTest {
        val broken = AccountId("broken-member")
        world.carrier.onPush = { _, target -> if (target == broken) throw IOException("push refused") }
        val a = writeSource("a.bin", 1_000)
        val b = writeSource("b.bin", 2_000)
        val ready = prepare(a, b)
        val members = listOf(AccountId("member-1"), broken, AccountId("member-2"))
        val expected = ready.flatMap { attachment -> members.map { attachment.fileId to it } }

        // A push that cannot start is logged; the text is already on its way and the send goes on.
        svc.startPushes(ready.map { it.fileId }, members)

        assertEquals(expected.toSet(), world.carrier.pushes.toSet(), "a failed pair does not skip the others")
        assertEquals(expected.size, world.carrier.pushes.size, "each pair is attempted exactly once")
        // Nothing released the send's copies: the failed push is not a failed send.
        for (attachment in ready) {
            assertNotNull(descriptors.findById(attachment.fileId), "the send's copy survives a failed push")
        }
        // The send's own path still confirms: the landed message keeps its files.
        land(ready)
        svc.confirm(ready)
        for (attachment in ready) {
            assertNotNull(descriptors.findById(attachment.fileId), "confirm after a failed push keeps the file")
        }
        assertEquals(ready.map { it.fileId.value }.toSet(), storeFileNames().toSet())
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
        MessageAttachment(FileId("f".repeat(64)), trimmedEmoji, null, 1)
    }
}
