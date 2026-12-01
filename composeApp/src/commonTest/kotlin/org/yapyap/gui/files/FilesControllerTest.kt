package org.yapyap.gui.files

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.protocol.FileId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class FilesControllerTest {
    private val fileA = FileId("a".repeat(64))
    private val fileB = FileId("b".repeat(64))

    private fun TestScope.started(files: FakeFileTransferService) =
        FilesController(backgroundScope, files) { error(it) }.also {
            it.start()
            runCurrent()
        }

    @Test
    fun watch_readsTheFileOnce() = runTest {
        val files = FakeFileTransferService()
        files.states[fileA] = FileState.Failed
        val controller = started(files)

        controller.watch(fileA)
        runCurrent()

        assertEquals(FileState.Failed, controller.states.value[fileA])
        assertEquals(1, files.reads[fileA])
    }

    @Test
    fun fileChanges_manyProgressSteps_areConflatedIntoFewReads() = runTest {
        val files = FakeFileTransferService()
        val controller = started(files)
        controller.watch(fileA)
        runCurrent()

        repeat(100) { files.change(fileA, FileState.Receiving(it.toLong(), 100, stalled = false)) }
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(FileState.Receiving(99, 100, stalled = false), controller.states.value[fileA])
        assertTrue(files.reads.getValue(fileA) <= 3, "reads: ${files.reads[fileA]}")
    }

    @Test
    fun fileChanges_forAnUnwatchedFile_areNotRead() = runTest {
        val files = FakeFileTransferService()
        val controller = started(files)
        controller.watch(fileA)
        runCurrent()

        files.change(fileB, FileState.Failed)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertNull(files.reads[fileB])
        assertNull(controller.states.value[fileB])
    }

    @Test
    fun fileChanges_duringTheFirstRead_isReadAgain() = runTest {
        val files = FakeFileTransferService()
        files.duringRead = { id ->
            files.duringRead = null
            files.change(id, FileState.Requesting(unavailable = false))
        }
        val controller = started(files)

        controller.watch(fileA)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(FileState.Requesting(unavailable = false), controller.states.value[fileA])
    }

    @Test
    fun unwatch_lastView_keepsTheLastState() = runTest {
        val files = FakeFileTransferService()
        val controller = started(files)
        controller.watch(fileA)
        controller.watch(fileA)
        runCurrent()

        controller.unwatch(fileA)
        controller.unwatch(fileA)

        assertEquals(FileState.NotDownloaded, controller.states.value[fileA])
        assertEquals(1, files.reads[fileA])
    }

    @Test
    fun watch_afterUnwatch_showsTheLastStateWhileReadingAgain() = runTest {
        val files = FakeFileTransferService()
        val controller = started(files)
        controller.watch(fileA)
        runCurrent()
        controller.unwatch(fileA)
        files.states[fileA] = FileState.Failed

        controller.watch(fileA)
        assertEquals(FileState.NotDownloaded, controller.states.value[fileA])
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(FileState.Failed, controller.states.value[fileA])
        assertEquals(2, files.reads[fileA])
    }

    @Test
    fun download_cancel_delete_reachTheService() = runTest {
        val files = FakeFileTransferService()
        val controller = started(files)

        controller.download(fileA)
        controller.cancel(fileA)
        controller.delete(fileB)
        runCurrent()

        assertEquals(listOf("download" to fileA, "cancel" to fileA, "delete" to fileB), files.actions)
    }
}
