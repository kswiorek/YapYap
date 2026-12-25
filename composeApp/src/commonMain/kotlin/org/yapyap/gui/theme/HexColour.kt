package org.yapyap.gui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/** Parses `#RRGGBB` (any case) into an opaque colour; null for anything else. */
fun parseHexColour(hex: String?): Color? {
    if (hex == null || hex.length != 7 || hex[0] != '#') return null
    val digits = hex.substring(1)
    if (!digits.all { it in "0123456789abcdefABCDEF" }) return null
    return Color(0xFF000000.toInt() or digits.toInt(16))
}

/** [colour] as [parseHexColour] reads it, without its transparency. */
fun hexColour(colour: Color): String =
    "#" + (colour.toArgb() and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()
