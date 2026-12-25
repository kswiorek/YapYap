package org.yapyap.gui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import org.yapyap.gui.prefs.AppearancePrefs

/**
 * The colours a user picks for a custom palette; [customPalette] derives the others from them. [key] names the colour in
 * the preferences, so it never changes.
 */
enum class PaletteColour(val key: String) {
    SIDEBAR("sidebar"),
    CHAT("chat"),
    BOXES("boxes"),
    CODE("code"),
    TEXT("text"),
    TEXT_MUTED("textMuted"),
    ACCENT("accent"),
    ;

    /** This colour in [colors]. */
    fun of(colors: YapColors): Color = when (this) {
        SIDEBAR -> colors.bgApp
        CHAT -> colors.bgChat
        BOXES -> colors.bgSurface
        CODE -> colors.codeBg
        TEXT -> colors.textDefault
        TEXT_MUTED -> colors.textMuted
        ACCENT -> colors.brand
    }
}

/** The least contrast of text with what it is drawn on (WCAG AA). */
private const val READABLE_CONTRAST = 4.5f

/**
 * [base] with the colours [picked] by [PaletteColour.key], as `#RRGGBB`. Only what follows from a picked colour changes,
 * so with nothing picked it is [base]; a key or a colour this version can't read is left out.
 */
fun customPalette(base: YapColors, picked: Map<String, String>): YapColors {
    fun pick(colour: PaletteColour): Color? = parseHexColour(picked[colour.key])
    var colors = base
    pick(PaletteColour.SIDEBAR)?.let { colors = colors.copy(bgApp = it) }
    pick(PaletteColour.CHAT)?.let { colors = colors.copy(bgChat = it) }
    pick(PaletteColour.TEXT)?.let {
        colors = colors.copy(textDefault = it, textStrong = it, iconHover = it)
    }
    pick(PaletteColour.BOXES)?.let {
        colors = colors.copy(
            bgSurface = it,
            bgRaised = lerp(it, colors.bgChat, 0.4f),
            bgSurfaceHigh = lerp(it, colors.textDefault, 0.02f),
            bgSurfaceHighest = lerp(it, colors.textDefault, 0.03f),
            bgAccent = lerp(it, colors.textDefault, 0.05f),
        )
    }
    pick(PaletteColour.CODE)?.let {
        colors = colors.copy(codeBg = it, codeBorder = lerp(it, colors.textDefault, 0.17f))
    }
    pick(PaletteColour.TEXT_MUTED)?.let {
        val subtle = lerp(it, colors.textDefault, 0.35f)
        colors = colors.copy(
            textMuted = it,
            textSubtle = subtle,
            textPlaceholder = lerp(it, colors.bgSurface, 0.5f),
            iconMuted = it,
            iconDefault = subtle,
        )
    }
    pick(PaletteColour.ACCENT)?.let {
        val text = readableOn(it, colors.bgChat, colors.textDefault)
        colors = colors.copy(
            brand = it,
            brandHover = lerp(it, Color.Black, 0.22f),
            brandActive = lerp(it, Color.Black, 0.33f),
            brandSubtle = lerp(it, Color.White, 0.35f),
            onBrand = if (contrast(Color.White, it) >= contrast(Color.Black, it)) Color.White else Color.Black,
            borderFocus = it,
            textLink = text,
            textBrand = text,
            mentionBg = it.copy(alpha = base.mentionBg.alpha),
            mentionFg = lerp(text, colors.textDefault, 0.5f),
        )
    }
    return colors
}

/** The colours [appearance] asks for, in its dark or light half as [dark] says. */
fun paletteOf(appearance: AppearancePrefs, dark: Boolean): YapColors {
    val base = if (dark) YapDarkColors else YapLightColors
    if (!appearance.customColours) return base
    return customPalette(base, if (dark) appearance.customDark else appearance.customLight)
}

/** The contrast ratio of two opaque colours (WCAG): 1 for the same colour, 21 for black on white. */
internal fun contrast(a: Color, b: Color): Float {
    val lighter = maxOf(a.luminance(), b.luminance())
    val darker = minOf(a.luminance(), b.luminance())
    return (lighter + 0.05f) / (darker + 0.05f)
}

/** [colour] moved towards [text] until it can be read on [background]. */
private fun readableOn(colour: Color, background: Color, text: Color): Color =
    (0..9).map { lerp(colour, text, it / 10f) }.firstOrNull { contrast(it, background) >= READABLE_CONTRAST } ?: text
