@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.session

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import org.yapyap.gui.platform.PickedFiles
import org.yapyap.gui.platform.localFile
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager

/**
 * What other apps shared through the share sheet. iOS hands it to our share extension (iosApp/ShareExtension), a process
 * of its own, which leaves each share as a folder in the app group's `Library/Caches/shares` and opens the app: the
 * files in `files/<number>/<name>`, a text or a link in `text`. The folder appears there only once it is complete.
 */
object IosShares {
    /** So that a second call, as when the app both opens and becomes active, finds nothing left instead of a part. */
    private val taking = Mutex()

    /** Offers what waits there as one share, the room to be picked. A share is taken once, whoever asks. */
    fun receive(session: YapSession) {
        session.scope.launch(Dispatchers.IO) {
            val shares = taking.withLock { runGuarded { PickedFiles.take(waiting()) }.getOrDefault(emptyList()) }
            val files = shares.flatMap { share -> sharedFiles(Path(share, "files")) }.mapNotNull(::localFile)
            val text = shares.mapNotNull { share -> textIn(Path(share, "text")) }.joinToString("\n").ifBlank { null }
            if (files.isNotEmpty() || text != null) session.share(IncomingShare(files, text))
        }
    }

    private fun waiting(): List<Path> {
        val group = (NSBundle.mainBundle.objectForInfoDictionaryKey("YapYapAppGroup") as? String).orEmpty()
        val shared = NSFileManager.defaultManager.containerURLForSecurityApplicationGroupIdentifier(group)?.path
            ?: return emptyList()
        return childrenOf(Path(shared, "Library/Caches/shares"))
    }

    private fun sharedFiles(directory: Path): List<Path> =
        childrenOf(directory).sortedBy { it.name.toIntOrNull() }.flatMap(::childrenOf)

    private fun childrenOf(directory: Path): List<Path> =
        if (SystemFileSystem.exists(directory)) SystemFileSystem.list(directory).toList() else emptyList()

    private fun textIn(file: Path): String? = runGuarded {
        if (!SystemFileSystem.exists(file)) return null
        SystemFileSystem.source(file).buffered().use { it.readString() }
    }.getOrNull()
}
