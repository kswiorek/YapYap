package org.yapyap.gui.theme

import androidx.compose.ui.graphics.Color

/** A colour as its [hue] in degrees (0 until 360), [saturation] and [value] (0..1): the axes a colour picker moves on. */
data class Hsv(val hue: Float, val saturation: Float, val value: Float) {
    fun toColour(): Color = Color.hsv(hue, saturation, value)

    companion object {
        fun of(colour: Color): Hsv {
            val max = maxOf(colour.red, colour.green, colour.blue)
            val range = max - minOf(colour.red, colour.green, colour.blue)
            val sixth = when {
                range == 0f -> 0f
                max == colour.red -> (colour.green - colour.blue) / range
                max == colour.green -> 2 + (colour.blue - colour.red) / range
                else -> 4 + (colour.red - colour.green) / range
            }
            return Hsv((sixth * 60 + 360) % 360, if (max == 0f) 0f else range / max, max)
        }
    }
}
