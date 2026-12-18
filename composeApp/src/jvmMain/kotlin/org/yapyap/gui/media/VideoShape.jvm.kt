package org.yapyap.gui.media

import org.yapyap.orchestrator.file.FileSource

actual suspend fun readVideoShape(source: FileSource): VideoShape? = readHeader(source, ::containerShape)
