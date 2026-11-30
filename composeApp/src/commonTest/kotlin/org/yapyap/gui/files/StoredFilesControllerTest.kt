package org.yapyap.gui.files

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.StoredFile
import org.yapyap.protocol.FileId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class StoredFilesControllerTest {
    private val fileA = FileId("a".repeat(64))

    private val storedFile = StoredFile(
        fileId = fileA,
        fileName = "a.bin",
        mimeType = null,
        totalBytes = 10,
        storage = FileStorage.COPY,
        createdAt = Instant.fromEpochMilliseconds(0),
        origin = null,
        state = FileState.Failed,
    )

    private fun TestScope.started(files: FakeFileTransferService) =
        StoredFilesController(backgroundScope, files) { error("read failed") }.also {
            it.start()
            runCurrent()
        }

    @Test
    fun start_readsEverythingStoredOnce() = runTest {
        val files = FakeFileTransferService()
        files.stored = listOf(storedFile)

        val controller = started(files)

        assertEquals(listOf(storedFile), controller.stored.value)
        assertEquals(1, files.storedReads)
    }

    @Test
    fun fileChanges_burst_readsOnceAfterTheDebounce() = runTest {
        val files = FakeFileTransferService()
        started(files)

        repeat(20) { files.change(fileA, FileState.Receiving(it.toLong(), 100, stalled = false)) }
        advanceTimeBy(499.milliseconds)
        runCurrent()
        assertEquals(1, files.storedReads)

        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(2, files.storedReads)

        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(2, files.storedReads)
    }
}
