package org.yapyap.gui.files

import org.yapyap.gui.platform.LocalFile

/** A file waiting in the attach tray; [keepCopy] is the user's choice for its `PickedFile`. */
data class AttachedFile(val key: String, val file: LocalFile, val keepCopy: Boolean)
