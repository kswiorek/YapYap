package org.yapyap.gui.screens.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.TachometerAlt
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFilledIconButton
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_limit_open
import yapyap.composeapp.generated.resources.call_mute_for_me
import yapyap.composeapp.generated.resources.call_share_stop_watching
import yapyap.composeapp.generated.resources.call_tray_close
import yapyap.composeapp.generated.resources.call_tray_empty
import yapyap.composeapp.generated.resources.call_tray_open
import yapyap.composeapp.generated.resources.call_unmute_for_me
import yapyap.composeapp.generated.resources.call_volume_percent
import yapyap.composeapp.generated.resources.room_unknown_user

/** The most of the call view the open tray takes; the rest of it scrolls. */
private const val TRAY_SHARE = 0.45f

/** How far, in dp, the tray's handle is dragged before it opens or closes. */
private const val DRAG_TO_TOGGLE = 24f

/** What the tray offers for the large screen; null hides a button. */
class StreamActions(
    val title: String,
    val volume: Double,
    val onVolume: (Double) -> Unit,
    val onStopWatching: (() -> Unit)?,
)

/**
 * The settings of a call, pulled up from above its buttons: the large screen ([stream]), and each other person's volume and
 * what they are sent of our screen.
 * Its handle is dragged or clicked; [open] is the parent's to keep.
 */
@Composable
fun CallTray(
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    stream: StreamActions?,
    others: List<AccountId>,
    people: CallPeople,
    /** Deafen as a row, where the buttons have no room for it; null leaves it out. */
    deafen: (@Composable () -> Unit)?,
    /** The height of the call view. */
    available: Dp,
) {
    val colors = yapColors
    val wide = LocalWidthClass.current != WidthClass.Compact
    Column(Modifier.fillMaxWidth()) {
        TrayHandle(open, onOpen)
        AnimatedVisibility(open) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = available * TRAY_SHARE).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp).padding(bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
                    stream?.let { StreamSettings(it) }
                    val names = others.map { it to (people.names[it] ?: stringResource(Res.string.room_unknown_user)) }
                    val columns = if (wide && names.size > 1) 2 else 1
                    names.chunked(columns).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            row.forEach { (account, name) -> PersonVolume(account, name, people, Modifier.weight(1f)) }
                            if (row.size < columns) Spacer(Modifier.weight(1f))
                        }
                    }
                    if (others.isEmpty() && stream == null) {
                        BasicText(
                            stringResource(Res.string.call_tray_empty),
                            style = yapType.bodySm.copy(color = colors.textMuted),
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    deafen?.invoke()
                }
            }
        }
    }
}

@Composable
private fun TrayHandle(open: Boolean, onOpen: (Boolean) -> Unit) {
    val density = LocalDensity.current
    var dragged by remember { mutableFloatStateOf(0f) }
    val state = rememberDraggableState { dragged += it }
    val label = stringResource(if (open) Res.string.call_tray_close else Res.string.call_tray_open)
    Box(
        Modifier.fillMaxWidth().height(if (touchInput()) 32.dp else 24.dp)
            .draggable(
                state,
                Orientation.Vertical,
                onDragStarted = { dragged = 0f },
                onDragStopped = {
                    val distance = with(density) { DRAG_TO_TOGGLE.dp.toPx() }
                    if (dragged < -distance) onOpen(true)
                    if (dragged > distance) onOpen(false)
                },
            )
            .clickable(interactionSource = null, indication = null, role = Role.Button) { onOpen(!open) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (open) FontAwesomeIcons.Solid.ChevronDown else FontAwesomeIcons.Solid.ChevronUp,
            label,
            Modifier.size(14.dp),
            yapColors.iconDefault,
        )
    }
}

/** A watched screen's title, its volume and the button to stop watching. */
@Composable
internal fun StreamSettings(stream: StreamActions, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { VolumeSlider(stream.title, stream.volume, stream.onVolume) }
        stream.onStopWatching?.let {
            Spacer(Modifier.width(8.dp))
            YapFilledIconButton(
                FontAwesomeIcons.Solid.EyeSlash,
                stringResource(Res.string.call_share_stop_watching),
                it,
            )
        }
    }
}

@Composable
private fun PersonVolume(account: AccountId, name: String, people: CallPeople, modifier: Modifier) {
    val muted = account in people.mutedForMe
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            VolumeSlider(name, people.volumes[account] ?: 1.0) { people.onVolume(account, it) }
        }
        Spacer(Modifier.width(8.dp))
        YapFilledIconButton(
            if (muted) FontAwesomeIcons.Solid.VolumeMute else FontAwesomeIcons.Solid.VolumeUp,
            stringResource(if (muted) Res.string.call_unmute_for_me else Res.string.call_mute_for_me),
            { people.onToggleMuted(account) },
        )
        people.onLimit?.let { open ->
            Spacer(Modifier.width(8.dp))
            YapFilledIconButton(
                FontAwesomeIcons.Solid.TachometerAlt,
                stringResource(Res.string.call_limit_open),
                { open(account) },
                variant = if (account in people.limited) YapButtonVariant.Primary else YapButtonVariant.Secondary,
            )
        }
    }
}

/**
 * A 0 to 200 % volume slider with its label and percentage. The dragged value is held here and saved once the
 * drag ends; [saved] is the value the prefs hold and takes over again when it changes.
 */
@Composable
internal fun VolumeSlider(label: String, saved: Double, onSave: (Double) -> Unit) {
    val colors = yapColors
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(saved) { dragging = null }
    val shown = dragging ?: saved.toFloat()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                label,
                style = yapType.headingXs.copy(color = colors.textMuted),
                modifier = Modifier.weight(1f),
            )
            BasicText(
                stringResource(Res.string.call_volume_percent, (shown * 100).roundToInt()),
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
            )
        }
        Slider(
            value = shown,
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { onSave(it.toDouble()) } },
            valueRange = 0f..2f,
            colors = SliderDefaults.colors(
                thumbColor = colors.brand,
                activeTrackColor = colors.brand,
                inactiveTrackColor = colors.borderNormal,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

