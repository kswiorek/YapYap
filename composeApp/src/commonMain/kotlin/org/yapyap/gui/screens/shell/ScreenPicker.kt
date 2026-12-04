package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.WindowMaximize
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.media.AudioApp
import org.yapyap.media.AudioAppId
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MediaDeviceKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_share_audio_from
import yapyap.composeapp.generated.resources.call_share_cancel
import yapyap.composeapp.generated.resources.call_share_choose_screen
import yapyap.composeapp.generated.resources.call_share_choose_window
import yapyap.composeapp.generated.resources.call_share_loading
import yapyap.composeapp.generated.resources.call_share_no_app_sound
import yapyap.composeapp.generated.resources.call_share_no_sound
import yapyap.composeapp.generated.resources.call_share_none
import yapyap.composeapp.generated.resources.call_share_screen
import yapyap.composeapp.generated.resources.call_share_screens
import yapyap.composeapp.generated.resources.call_share_system_hint
import yapyap.composeapp.generated.resources.call_share_title
import yapyap.composeapp.generated.resources.call_share_window
import yapyap.composeapp.generated.resources.call_share_windows

/**
 * Picks a screen or window to share; [load] lists them each time it opens (windows come and go). With
 * [loadAudioApps] the dialog also asks whose sound goes along: "No sound" (the default) or one app playing now.
 * [onPick] gets the chosen screen and that app (null for no sound).
 */
@Composable
fun ScreenPickerDialog(
    load: suspend () -> List<MediaDevice>,
    loadAudioApps: (suspend () -> List<AudioApp>)?,
    onPick: (MediaDeviceId, AudioAppId?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = yapColors
    var devices by remember { mutableStateOf<List<MediaDevice>?>(null) }
    var apps by remember { mutableStateOf<List<AudioApp>?>(null) }
    var selectedApp by remember { mutableStateOf<AudioAppId?>(null) }
    LaunchedEffect(Unit) { devices = runGuarded { load() }.getOrDefault(emptyList()) }
    LaunchedEffect(Unit) {
        loadAudioApps?.let { list -> apps = runGuarded { list() }.getOrDefault(emptyList()) }
    }
    val loaded = devices

    ScrimOverlay(onDismiss = onDismiss, maxContentWidth = 520.dp) {
        YapDialogCard {
            BasicText(
                stringResource(Res.string.call_share_title),
                style = yapType.headingMd.copy(color = colors.textStrong),
            )
            if (loaded == null) {
                BasicText(
                    stringResource(Res.string.call_share_loading),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                val screens = loaded.filter { it.kind == MediaDeviceKind.SCREEN }
                val windows = loaded.filter { it.kind == MediaDeviceKind.WINDOW }
                if (screens.isEmpty() && windows.isEmpty()) {
                    BasicText(
                        stringResource(Res.string.call_share_none),
                        style = yapType.bodySm.copy(color = colors.textMuted),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                // A desktop full of windows scrolls here, keeping Cancel in view.
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    if (loadAudioApps != null) {
                        AudioFromSection(apps, selectedApp) { selectedApp = it }
                    }
                    val pick: (MediaDeviceId) -> Unit = { id -> onPick(id, selectedApp) }
                    if (screens.isNotEmpty()) {
                        PickerSection(
                            stringResource(Res.string.call_share_screens),
                            FontAwesomeIcons.Solid.Desktop,
                            screens,
                            pick
                        )
                    }
                    if (windows.isNotEmpty()) {
                        PickerSection(
                            stringResource(Res.string.call_share_windows),
                            FontAwesomeIcons.Solid.WindowMaximize,
                            windows,
                            pick
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                YapButton(
                    stringResource(Res.string.call_share_cancel),
                    onDismiss,
                    variant = YapButtonVariant.Secondary,
                )
            }
        }
    }
}

@Composable
private fun PickerSection(title: String, icon: ImageVector, devices: List<MediaDevice>, onPick: (MediaDeviceId) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        BasicText(
            title.uppercase(),
            style = yapType.headingXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(bottom = 4.dp),
        )
        devices.forEach { device -> PickerRow(device, icon) { onPick(device.id) } }
    }
}

/**
 * The "Audio from" choice: "No sound" first, then the apps playing now (none: a line saying so). Single-select;
 * the selected row shows a check mark on the active background, like the device menus.
 */
@Composable
private fun AudioFromSection(apps: List<AudioApp>?, selected: AudioAppId?, onSelect: (AudioAppId?) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        BasicText(
            stringResource(Res.string.call_share_audio_from).uppercase(),
            style = yapType.headingXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(bottom = 4.dp),
        )
        AudioAppRow(stringResource(Res.string.call_share_no_sound), selected == null) { onSelect(null) }
        apps?.forEach { app -> AudioAppRow(app.name, selected == app.id) { onSelect(app.id) } }
        if (apps != null && apps.isEmpty()) {
            BasicText(
                stringResource(Res.string.call_share_no_app_sound),
                style = yapType.bodySm.copy(color = yapColors.textMuted),
                modifier = Modifier.padding(10.dp),
            )
        }
    }
}

@Composable
private fun AudioAppRow(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(
                when {
                    selected -> colors.modActive
                    hovered -> colors.modHover
                    else -> Color.Transparent
                },
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.RadioButton, onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Icon(FontAwesomeIcons.Solid.Check, label, Modifier.size(16.dp), colors.iconDefault)
        } else {
            Spacer(Modifier.size(16.dp))
        }
        Spacer(Modifier.width(10.dp))
        BasicText(
            label,
            style = yapType.bodySmMedium.copy(color = colors.textDefault),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** One screen or window: its icon, then its name; a [MediaDevice.systemPicker] entry adds the system's hint. */
@Composable
private fun PickerRow(device: MediaDevice, icon: ImageVector, onClick: () -> Unit) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val isScreen = device.kind == MediaDeviceKind.SCREEN
    val label = when {
        device.systemPicker && isScreen -> stringResource(Res.string.call_share_choose_screen)
        device.systemPicker -> stringResource(Res.string.call_share_choose_window)
        device.label.isNotEmpty() -> device.label
        isScreen -> stringResource(Res.string.call_share_screen)
        else -> stringResource(Res.string.call_share_window)
    }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (hovered) colors.modHover else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, label, Modifier.size(16.dp), colors.iconDefault)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                label,
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (device.systemPicker) {
                BasicText(
                    stringResource(Res.string.call_share_system_hint),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
