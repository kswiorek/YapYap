package org.yapyap.gui.media

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.protocol.envelopes.MediaSize

actual suspend fun readImageSize(source: FileSource): MediaSize? = readHeader(source, ::containerImageSize)
