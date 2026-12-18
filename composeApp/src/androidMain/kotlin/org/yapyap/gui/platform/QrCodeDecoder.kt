package org.yapyap.gui.platform

import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** Decodes a QR code from a single luminance plane; null when the frame holds none. */
internal fun decodeQr(luminance: ByteArray, width: Int, height: Int): String? = runCatching {
    val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
}.getOrNull()
