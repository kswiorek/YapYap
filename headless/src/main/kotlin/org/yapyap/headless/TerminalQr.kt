package org.yapyap.headless

import qrcode.raw.ErrorCorrectionLevel
import qrcode.raw.QRCodeProcessor

/** The QR's quiet zone in modules: four on every side, as the code's spec requires. */
internal const val QUIET_MODULES = 4

/**
 * [text] as a QR code (error correction M, as the GUI's invite) in half-block characters, two module rows per line.
 * The light modules and the quiet zone are drawn, so the code reads on the usual dark terminal (and in journald or a
 * Home Assistant log) as dark modules on a light ground.
 */
internal fun terminalQr(text: String): String {
    val modules = QRCodeProcessor(text, ErrorCorrectionLevel.MEDIUM).encode()
    val size = modules.size + QUIET_MODULES * 2
    fun light(row: Int, col: Int): Boolean {
        val r = row - QUIET_MODULES
        val c = col - QUIET_MODULES
        if (r !in modules.indices || c !in modules.indices) return row < size
        return !modules[r][c].dark
    }
    return buildString {
        for (row in 0 until size step 2) {
            for (col in 0 until size) {
                val top = light(row, col)
                val bottom = light(row + 1, col)
                append(
                    when {
                        top && bottom -> '█'
                        top -> '▀'
                        bottom -> '▄'
                        else -> ' '
                    },
                )
            }
            append('\n')
        }
    }
}
