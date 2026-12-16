package org.yapyap.gui.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MediaSize
import org.yapyap.orchestrator.runtime.message.PickedFile
import java.io.File

/** The largest file read for resizing, and the most pixels a picture may have, so a hostile file cannot exhaust memory. */
private const val MAX_SOURCE_BYTES = 64L * 1024 * 1024
private const val MAX_SOURCE_PIXELS = 64L * 1024 * 1024
private const val JPEG_QUALITY = 88

/** A resized profile image, encoded: JPEG, or PNG when the picture has transparency. */
internal class ResizedImage(val bytes: ByteArray, val mimeType: String, val extension: String, val size: MediaSize)

actual suspend fun prepareProfileImage(file: LocalFile, kind: ProfileImageKind): PickedFile? {
    val path = (file.source as? FileSource.LocalPath)?.path?.toString() ?: return null
    return withContext(Dispatchers.IO) {
        runGuarded {
            val source = File(path)
            if (source.length() > MAX_SOURCE_BYTES) return@runGuarded null
            val resized = resizeProfileImage(source.readBytes(), kind) ?: return@runGuarded null
            val temporary = File.createTempFile("yapyap-profile-", ".${resized.extension}")
            temporary.deleteOnExit()
            temporary.writeBytes(resized.bytes)
            PickedFile(
                fileName = "${file.name.substringBeforeLast('.')}.${resized.extension}",
                mimeType = resized.mimeType,
                source = FileSource.LocalPath(Path(temporary.path)),
                keepCopy = true,
                mediaSize = resized.size,
            )
        }.getOrNull()
    }
}

actual fun discardPreparedProfileImage(file: PickedFile) {
    (file.source as? FileSource.LocalPath)?.let { File(it.path.toString()).delete() }
}

/**
 * Decodes [bytes] in full, crops and shrinks them per [planProfileResize], and encodes the result; null when
 * they are not a whole readable image. The decode is strict: a damaged or truncated file is refused rather than
 * drawn as the part that could be read.
 */
internal fun resizeProfileImage(bytes: ByteArray, kind: ProfileImageKind): ResizedImage? =
    decodeStrictly(bytes)?.use { image ->
        val plan = planProfileResize(MediaSize(image.width, image.height), kind)
        val opaque = image.imageInfo.colorInfo.alphaType == ColorAlphaType.OPAQUE
        val format = if (opaque) EncodedImageFormat.JPEG else EncodedImageFormat.PNG
        val encoded = Surface.makeRasterN32Premul(plan.output.width, plan.output.height).use { surface ->
            surface.canvas.drawFitted(image, plan)
            surface.makeImageSnapshot()
                .use { snapshot -> snapshot.encodeToData(format, JPEG_QUALITY)?.use { it.bytes } }
        } ?: return@use null
        if (opaque) ResizedImage(encoded, "image/jpeg", "jpg", plan.output)
        else ResizedImage(encoded, "image/png", "png", plan.output)
    }

/** The first frame of [bytes] decoded into memory; null past [MAX_SOURCE_PIXELS], throws when the data is not a complete image. */
private fun decodeStrictly(bytes: ByteArray): Image? =
    Data.makeFromBytes(bytes).use { data ->
        Codec.makeFromData(data).use { codec ->
            if (codec.width.toLong() * codec.height > MAX_SOURCE_PIXELS) return@use null
            codec.readPixels().use { bitmap -> Image.makeFromBitmap(bitmap) }
        }
    }

private fun Canvas.drawFitted(image: Image, plan: ProfileResizePlan) {
    drawImageRect(
        image,
        Rect.makeXYWH(plan.cropX.toFloat(), plan.cropY.toFloat(), plan.cropWidth.toFloat(), plan.cropHeight.toFloat()),
        Rect.makeWH(plan.output.width.toFloat(), plan.output.height.toFloat()),
        FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
        null,
        true,
    )
}
