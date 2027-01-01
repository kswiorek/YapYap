package org.yapyap.gui.files

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import coil3.ImageLoader
import coil3.PlatformContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.gui.TestScene
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.platform.LocalFile
import org.yapyap.orchestrator.file.FileSource
import kotlin.test.Test
import kotlin.test.assertEquals

class AttachTrayTest {
    /** The height of the tray with one file called [name], on a phone's width. */
    private fun TestScope.trayHeight(name: String): Int {
        val file = LocalFile(name, "image/jpeg", 700_000, FileSource.LocalPath(Path(name)))
        var height = -1
        TestScene(this, 360, 400) {
            CompositionLocalProvider(LocalYapImageLoader provides ImageLoader(PlatformContext.INSTANCE)) {
            Box(Modifier.onSizeChanged { height = it.height }) {
                AttachTray(listOf(AttachedFile("key", file, keepCopy = true)), { _, _ -> }, {})
            }
            }
        }.use { it.settle() }
        return height
    }

    @Test
    fun chip_longFileName_staysOnOneLine() = runTest {
        assertEquals(trayHeight("a.jpg"), trayHeight("Screenshot_2026-12-28-21-14-09-123_com.android.settings.jpg"))
    }
}
