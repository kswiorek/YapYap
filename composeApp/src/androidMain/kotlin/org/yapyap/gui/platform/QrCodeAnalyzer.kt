package org.yapyap.gui.platform

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy

/** Feeds each camera frame's luminance plane to [decodeQr] and reports a decoded code once. */
internal class QrCodeAnalyzer(private val onText: (String) -> Unit) : ImageAnalysis.Analyzer {
    private var reported = false
    private var luminance = ByteArray(0)

    override fun analyze(image: ImageProxy) {
        try {
            if (reported) return
            val plane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val buffer = plane.buffer.duplicate()
            buffer.rewind()
            val size = width * height
            if (luminance.size != size) luminance = ByteArray(size)
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            if (pixelStride == 1) {
                if (rowStride == width) {
                    buffer.get(luminance)
                } else {
                    for (row in 0 until height) {
                        buffer.position(row * rowStride)
                        buffer.get(luminance, row * width, width)
                    }
                }
            } else {
                for (row in 0 until height) {
                    for (col in 0 until width) {
                        luminance[row * width + col] = buffer.get(row * rowStride + col * pixelStride)
                    }
                }
            }
            val text = decodeQr(luminance, width, height) ?: return
            reported = true
            onText(text)
        } catch (_: Exception) {
            // A malformed frame is skipped; analysis keeps running for the next one.
        } finally {
            runCatching { image.close() }
        }
    }
}
