package org.yapyap.gui.media

import org.yapyap.gui.platform.LocalFile
import org.yapyap.orchestrator.runtime.message.MediaSize
import org.yapyap.orchestrator.runtime.message.PickedFile
import kotlin.math.min
import kotlin.math.roundToInt

/** Which profile image is being prepared, and the largest it is kept at. */
enum class ProfileImageKind(val maxWidth: Int, val maxHeight: Int, val squareCrop: Boolean) {
    /** Cropped to a centred square, then shrunk to at most 512 px. */
    Avatar(maxWidth = 512, maxHeight = 512, squareCrop = true),

    /** Keeps its shape, shrunk to at most 1600 px on either side. */
    Background(maxWidth = 1600, maxHeight = 1600, squareCrop = false),
}

/** The part of the source that is kept ([cropX], [cropY], [cropWidth], [cropHeight]) and the size it is drawn at. */
data class ProfileResizePlan(
    val cropX: Int,
    val cropY: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    val output: MediaSize,
)

/** The crop and output size for a picture of [source] size: never enlarged, aspect ratio kept. */
fun planProfileResize(source: MediaSize, kind: ProfileImageKind): ProfileResizePlan {
    val cropWidth = if (kind.squareCrop) min(source.width, source.height) else source.width
    val cropHeight = if (kind.squareCrop) cropWidth else source.height
    val scale = minOf(1.0, kind.maxWidth.toDouble() / cropWidth, kind.maxHeight.toDouble() / cropHeight)
    return ProfileResizePlan(
        cropX = (source.width - cropWidth) / 2,
        cropY = (source.height - cropHeight) / 2,
        cropWidth = cropWidth,
        cropHeight = cropHeight,
        output = MediaSize(
            (cropWidth * scale).roundToInt().coerceAtLeast(1),
            (cropHeight * scale).roundToInt().coerceAtLeast(1),
        ),
    )
}

/**
 * A copy of the picked image [file] sized for a profile [kind], in a temporary file the core imports
 * (so it stays under the network's small-file limit), or null when it cannot be read as an image.
 * Where a platform cannot resize yet the file is passed on unchanged, and the core refuses it as too
 * large when it is.
 */
expect suspend fun prepareProfileImage(file: LocalFile, kind: ProfileImageKind): PickedFile?

/** Deletes the temporary file [prepareProfileImage] made for [file]; a no-op where the prepared file is the user's own. */
expect fun discardPreparedProfileImage(file: PickedFile)

/** The picked image as it is, for platforms that cannot resize: its size is read from the header. */
internal suspend fun unchangedProfileImage(file: LocalFile): PickedFile? {
    val size = readImageSize(file.source) ?: return null
    return PickedFile(file.name, file.mimeType, file.source, keepCopy = true, mediaSize = size)
}
