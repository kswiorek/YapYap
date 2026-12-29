package org.yapyap.gui.platform

import android.net.Uri
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

internal const val ANY_IMAGE = "image/*"

/**
 * Copies of the pictures pasted into the app. Android lets the app read a pasted one only until the clipboard or the
 * keyboard moves on, which may be before the message is sent.
 */
internal object PastedPictures {
    /** Emptied by the first paste of each process: what an earlier one took is sent or given up. */
    private val directory: File by lazy {
        File(appContext().cacheDir, "pasted").also {
            it.deleteRecursively()
            it.mkdirs()
        }
    }

    /** Copies the picture at [uri]. Throws when it can't be read. Blocking: call it off the main thread. */
    fun take(uri: Uri): LocalFile {
        val resolver = appContext().contentResolver
        val offered = resolver.localFile(uri) ?: throw IOException("Cannot read $uri")
        val copy = File(directory, Uuid.random().toString())
        resolver.openInput(offered.source).use { input -> copy.outputStream().use { input.copyTo(it) } }
        return offered.copy(sizeBytes = copy.length(), source = FileSource.LocalPath(Path(copy.path)), copyOnly = true)
    }
}
