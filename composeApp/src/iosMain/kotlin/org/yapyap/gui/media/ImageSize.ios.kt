package org.yapyap.gui.media

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MediaSize

/** Not read here yet: the message carries no size and the row grows when the image loads. */
actual suspend fun readImageSize(source: FileSource): MediaSize? = null
