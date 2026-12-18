package org.yapyap.gui.screens.shell

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import qrcode.raw.ErrorCorrectionLevel
import qrcode.raw.QRCodeProcessor
import kotlin.math.floor
import kotlin.math.min

/** The QR's quiet zone in modules: four on every side, as the code's spec requires. */
internal const val INVITE_QR_QUIET_MODULES = 4

/** The dark modules of [text]'s QR code at error correction M. */
internal fun inviteQrModules(text: String): Array<BooleanArray> =
    QRCodeProcessor(text, ErrorCorrectionLevel.MEDIUM).encode()
        .map { row -> BooleanArray(row.size) { col -> row[col].dark } }
        .toTypedArray()

/** [code] as a QR code on white, sized to the slot with its quiet zone; crisp modules at whole pixels. */
@Composable
fun InviteQr(code: String, modifier: Modifier = Modifier) {
    val modules = remember(code) { inviteQrModules(code) }
    Canvas(modifier.background(Color.White)) {
        val cells = modules.size + INVITE_QR_QUIET_MODULES * 2
        val cell = floor(min(size.width, size.height) / cells)
        if (cell <= 0f) return@Canvas
        val grid = cell * cells
        val x0 = floor((size.width - grid) / 2f)
        val y0 = floor((size.height - grid) / 2f)
        modules.forEachIndexed { row, values ->
            values.forEachIndexed { col, dark ->
                if (dark) {
                    drawRect(
                        Color.Black,
                        Offset(
                            x0 + (col + INVITE_QR_QUIET_MODULES) * cell,
                            y0 + (row + INVITE_QR_QUIET_MODULES) * cell,
                        ),
                        Size(cell, cell),
                    )
                }
            }
        }
    }
}
