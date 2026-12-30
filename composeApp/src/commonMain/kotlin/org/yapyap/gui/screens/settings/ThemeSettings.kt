package org.yapyap.gui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.SearchableRow
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapColourPicker
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.components.yapTouchTarget
import org.yapyap.gui.prefs.AppearancePrefs
import org.yapyap.gui.prefs.ThemeMode
import org.yapyap.gui.theme.PaletteColour
import org.yapyap.gui.theme.YapColors
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.hexColour
import org.yapyap.gui.theme.paletteOf
import org.yapyap.gui.theme.resolveDarkTheme
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.palette_accent
import yapyap.composeapp.generated.resources.palette_boxes
import yapyap.composeapp.generated.resources.palette_chat
import yapyap.composeapp.generated.resources.palette_code
import yapyap.composeapp.generated.resources.palette_reset
import yapyap.composeapp.generated.resources.palette_sidebar
import yapyap.composeapp.generated.resources.palette_text
import yapyap.composeapp.generated.resources.palette_text_muted
import yapyap.composeapp.generated.resources.settings_theme
import yapyap.composeapp.generated.resources.settings_theme_custom_dark
import yapyap.composeapp.generated.resources.settings_theme_custom_light
import yapyap.composeapp.generated.resources.settings_theme_dark
import yapyap.composeapp.generated.resources.settings_theme_light
import yapyap.composeapp.generated.resources.settings_theme_system
import yapyap.composeapp.generated.resources.settings_theme_system_desc

private val SWATCH_WIDTH = 136.dp
private val PICKER_WIDTH = 320.dp

private fun label(colour: PaletteColour): StringResource = when (colour) {
    PaletteColour.SIDEBAR -> Res.string.palette_sidebar
    PaletteColour.CHAT -> Res.string.palette_chat
    PaletteColour.BOXES -> Res.string.palette_boxes
    PaletteColour.CODE -> Res.string.palette_code
    PaletteColour.TEXT -> Res.string.palette_text
    PaletteColour.TEXT_MUTED -> Res.string.palette_text_muted
    PaletteColour.ACCENT -> Res.string.palette_accent
}

private fun name(dark: Boolean, custom: Boolean): StringResource = when {
    custom && dark -> Res.string.settings_theme_custom_dark
    custom -> Res.string.settings_theme_custom_light
    dark -> Res.string.settings_theme_dark
    else -> Res.string.settings_theme_light
}

/**
 * The theme as swatches: dark and light, each as it ships and custom, and a switch to follow the system. Following it,
 * the two swatches of a kind are chosen together and the system switches between them. The custom palette last clicked
 * is edited below, and the app shows it as it changes.
 */
@Composable
internal fun ThemeSettings(appearance: AppearancePrefs, onChange: ((AppearancePrefs) -> AppearancePrefs) -> Unit) {
    val colors = yapColors
    val shownDark = resolveDarkTheme(appearance.theme)
    val followsSystem = appearance.theme == ThemeMode.SYSTEM
    var editsDark by remember { mutableStateOf(shownDark) }
    val title = stringResource(Res.string.settings_theme)
    val swatches = listOf(false, true).flatMap { custom ->
        listOf(true, false).map { dark -> stringResource(name(dark, custom)) }
    }
    SearchableRow(title, description = swatches.joinToString()) { texts ->
        BasicText(
            title,
            style = yapType.bodyMdMedium.copy(color = colors.textDefault),
            modifier = Modifier.padding(top = 12.dp, bottom = 8.dp).then(texts),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            for (custom in listOf(false, true)) for (dark in listOf(true, false)) {
                ThemeSwatch(
                    name = stringResource(name(dark, custom)),
                    palette = paletteOf(appearance.copy(customColours = custom), dark),
                    selected = custom == appearance.customColours && (followsSystem || dark == shownDark),
                    onClick = {
                        editsDark = dark
                        onChange {
                            it.copy(
                                customColours = custom,
                                theme = if (it.theme == ThemeMode.SYSTEM) it.theme else if (dark) ThemeMode.DARK else ThemeMode.LIGHT,
                            )
                        }
                    },
                )
            }
        }
    }
    SettingsRow(
        stringResource(Res.string.settings_theme_system),
        stringResource(Res.string.settings_theme_system_desc),
    ) {
        YapSwitch(
            checked = followsSystem,
            onCheckedChange = { follow ->
                editsDark = shownDark
                val fixed = if (shownDark) ThemeMode.DARK else ThemeMode.LIGHT
                onChange { it.copy(theme = if (follow) ThemeMode.SYSTEM else fixed) }
            },
            label = stringResource(Res.string.settings_theme_system),
        )
    }
    if (appearance.customColours) {
        PaletteEditor(
            title = stringResource(name(editsDark, custom = true)),
            palette = paletteOf(appearance, editsDark),
            picked = if (editsDark) appearance.customDark else appearance.customLight,
            onPicked = { picked ->
                val dark = editsDark
                onChange { if (dark) it.copy(customDark = picked) else it.copy(customLight = picked) }
            },
        )
    }
}

/** A small picture of the app in [palette], with its [name] below. */
@Composable
private fun ThemeSwatch(name: String, palette: YapColors, selected: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.sm)
    Column(
        Modifier.width(SWATCH_WIDTH).clip(shape).selectable(selected, role = Role.RadioButton, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.fillMaxWidth().height(84.dp).clip(shape).background(palette.bgChat)
                .border(if (selected) 2.dp else 1.dp, if (selected) colors.brand else colors.borderStrong, shape),
        ) {
            Column(
                Modifier.width(40.dp).fillMaxHeight().background(palette.bgApp).padding(start = 8.dp, top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(palette.brand))
                Bar(24.dp, palette.textDefault)
                Bar(18.dp, palette.textMuted)
                Bar(22.dp, palette.textMuted)
            }
            Column(
                Modifier.weight(1f).fillMaxHeight().padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Bar(48.dp, palette.textDefault)
                Bar(64.dp, palette.textMuted)
                Box(
                    Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(3.dp)).background(palette.codeBg)
                        .padding(start = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { Bar(32.dp, palette.textLink) }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(3.dp)).background(palette.bgSurface)
                        .border(1.dp, palette.borderNormal, RoundedCornerShape(3.dp)),
                )
            }
        }
        BasicText(
            name,
            style = yapType.bodySmMedium.copy(color = if (selected) colors.textStrong else colors.textMuted),
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun Bar(width: Dp, colour: Color) {
    Box(Modifier.width(width).height(4.dp).clip(CircleShape).background(colour))
}

/** The colours of a custom palette, one of them open in a picker. [picked] holds only those that differ from the default. */
@Composable
private fun PaletteEditor(
    title: String,
    palette: YapColors,
    picked: Map<String, String>,
    onPicked: (Map<String, String>) -> Unit,
) {
    val colors = yapColors
    var open by remember { mutableStateOf(PaletteColour.ACCENT) }
    val shape = RoundedCornerShape(YapRadius.sm)
    val names = PaletteColour.entries.map { stringResource(label(it)) }
    SearchableRow(title, description = names.joinToString()) { texts ->
        Column(
            Modifier.fillMaxWidth().clip(shape).background(colors.modMuted).border(1.dp, colors.borderNormal, shape)
                .padding(16.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    title,
                    style = yapType.bodyMdMedium.copy(color = colors.textDefault),
                    modifier = Modifier.weight(1f).then(texts),
                )
                YapButton(
                    stringResource(Res.string.palette_reset),
                    onClick = { onPicked(emptyMap()) },
                    variant = YapButtonVariant.Secondary,
                    enabled = picked.isNotEmpty(),
                    compact = true,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.width(220.dp)) {
                    PaletteColour.entries.forEach { colour ->
                        ColourRow(stringResource(label(colour)), colour.of(palette), open == colour) { open = colour }
                    }
                }
                YapColourPicker(
                    colour = open.of(palette),
                    onPick = { onPicked(picked + (open.key to hexColour(it))) },
                    modifier = Modifier.widthIn(max = PICKER_WIDTH),
                )
            }
        }
    }
}

@Composable
private fun ColourRow(name: String, colour: Color, selected: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().yapTouchTarget()
            .yapClickable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp).clip(CircleShape).background(colour).border(1.dp, colors.borderStrong, CircleShape))
        BasicText(
            name,
            style = yapType.bodySm.copy(color = colors.textDefault),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        )
        BasicText(hexColour(colour), style = yapType.bodyXs.copy(color = colors.textMuted))
    }
}
