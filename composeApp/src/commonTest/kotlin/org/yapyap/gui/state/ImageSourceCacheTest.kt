package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.gui.files.FakeFileTransferService
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.protocol.FileId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ImageSourceCacheTest {
    private val file = FileId("a".repeat(64))
    private val files = FakeFileTransferService()
    private val source = FileSource.LocalPath(Path("/tmp/icon.jpg"))

    private fun TestScope.cache() = ImageSourceCache(backgroundScope, files).also {
        it.start()
        runCurrent()
    }

    @Test
    fun request_fileNotHeld_hasNoSource() = runTest {
        val cache = cache()

        cache.request(file)
        runCurrent()

        assertTrue(cache.sources.value.isEmpty())
    }

    @Test
    fun fileChange_onceTheFileIsHeld_givesTheSource() = runTest {
        val cache = cache()
        cache.request(file)
        runCurrent()

        files.change(file, FileState.Available(source))
        runCurrent()

        assertEquals(source, cache.sources.value[file])
    }

    @Test
    fun fileChange_ofAnUnrequestedFile_isNotRead() = runTest {
        val cache = cache()

        files.change(file, FileState.Available(source))
        runCurrent()

        assertTrue(cache.sources.value.isEmpty())
    }
}
