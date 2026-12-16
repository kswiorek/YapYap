package org.yapyap.gui.media

import org.yapyap.gui.platform.LocalFile
import org.yapyap.orchestrator.runtime.message.PickedFile

actual suspend fun prepareProfileImage(file: LocalFile, kind: ProfileImageKind): PickedFile? =
    unchangedProfileImage(file)

actual fun discardPreparedProfileImage(file: PickedFile) = Unit
