package org.yapyap.gui.files

import org.yapyap.gui.platform.LocalFile
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.protocol.envelopes.MediaSize

/**
 * A file waiting in the attach tray; [keepCopy] is the user's choice for its [toPicked] and
 * [mediaSize] the picture's size once it has been read (null for other files, or if it failed).
 */
data class AttachedFile(
    val key: String,
    val file: LocalFile,
    val keepCopy: Boolean,
    val mediaSize: MediaSize? = null,
) {
    fun toPicked(): PickedFile = PickedFile(file.name, file.mimeType, file.source, keepCopy, mediaSize)
}
