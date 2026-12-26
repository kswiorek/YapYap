package org.yapyap.gui.theme

import androidx.compose.ui.graphics.Color
import org.yapyap.gui.prefs.AppearancePrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CustomPaletteTest {
    @Test
    fun customPalette_nothingPicked_isTheBase() {
        assertEquals(YapDarkColors, customPalette(YapDarkColors, emptyMap()))
        assertEquals(YapLightColors, customPalette(YapLightColors, mapOf("later" to "#112233", "chat" to "blue")))
    }

    @Test
    fun customPalette_everyColour_isReadBackAsPicked() {
        for (base in listOf(YapDarkColors, YapLightColors)) for (colour in PaletteColour.entries) {
            assertEquals("#4080C0", hexColour(colour.of(customPalette(base, mapOf(colour.key to "#4080C0")))), colour.name)
        }
    }

    @Test
    fun customPalette_anyAccent_keepsLinksAndButtonTextReadable() {
        for (base in listOf(YapDarkColors, YapLightColors)) for (accent in listOf("#000000", "#FFFFFF", "#FFE100", "#0000FF")) {
            val colors = customPalette(base, mapOf("accent" to accent))
            assertTrue(contrast(colors.textLink, colors.bgChat) >= 4.5f, accent)
            assertTrue(contrast(colors.onBrand, colors.brand) >= 4.5f, accent)
        }
    }

    @Test
    fun paletteOf_customColours_usesTheHalfTheThemeShows() {
        val appearance = AppearancePrefs(customDark = mapOf("chat" to "#101010"), customLight = mapOf("chat" to "#F0F0F0"))
        assertEquals(YapDarkColors, paletteOf(appearance, dark = true))
        val custom = appearance.copy(customColours = true)
        assertEquals("#101010", hexColour(paletteOf(custom, dark = true).bgChat))
        assertEquals("#F0F0F0", hexColour(paletteOf(custom, dark = false).bgChat))
    }

    @Test
    fun hsv_ofAColour_givesItBack() {
        for (hex in listOf("#000000", "#FFFFFF", "#808080", "#FF4A74", "#00FF80", "#2040FF", "#FFE100")) {
            assertEquals(hex, hexColour(Hsv.of(parseHexColour(hex)!!).toColour()))
        }
    }

    @Test
    fun parseHexColour_anythingButSixDigits_isNull() {
        assertEquals(Color(0xFFABCDEF), parseHexColour("#abcDEF"))
        listOf(null, "", "abcdef", "#abc", "#abcdeg", "#+12345").forEach { assertNull(parseHexColour(it), it) }
    }
}
