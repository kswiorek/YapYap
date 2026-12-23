package org.yapyap.headless

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals

class TerminalQrTest {
    @Test
    fun terminalQr_drawnAsTerminalShowsIt_decodesToTheText() {
        val invite = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2Nzg5"
        val lines = terminalQr(invite).trimEnd('\n').split('\n')
        val width = lines.first().length
        val height = lines.size * 2
        val scale = 4
        // The terminal draws the blocks light on a dark ground.
        val pixels = IntArray(width * height * scale * scale) { index ->
            val x = (index % (width * scale)) / scale
            val y = (index / (width * scale)) / scale
            val cell = lines[y / 2][x]
            val light = when (cell) {
                '█' -> true
                '▀' -> y % 2 == 0
                '▄' -> y % 2 == 1
                else -> false
            }
            if (light) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val result = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width * scale, height * scale, pixels))),
        )
        assertEquals(invite, result.text)
    }
}
