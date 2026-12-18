package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Brands
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.brands.BluetoothB
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Headphones
import compose.icons.fontawesomeicons.solid.MobileAlt
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.YapActionList
import org.yapyap.media.AudioRoute
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MediaDeviceKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_output
import yapyap.composeapp.generated.resources.call_output_automatic
import yapyap.composeapp.generated.resources.call_output_bluetooth
import yapyap.composeapp.generated.resources.call_output_earpiece
import yapyap.composeapp.generated.resources.call_output_headset
import yapyap.composeapp.generated.resources.call_output_loudspeaker

/**
 * A phone call's output beside its other controls: shows the chosen output, and a tap lists the outputs in a sheet
 * (automatic, then each one connected). Draws nothing until the platform reports an output with a route.
 */
@Composable
fun AudioOutputControl(devices: List<MediaDevice>, selected: String?, onSelect: (MediaDeviceId?) -> Unit, size: Dp) {
    val outputs = devices.filter { it.kind == MediaDeviceKind.SPEAKER && it.route != null }
    if (outputs.isEmpty()) return
    val current = outputs.firstOrNull { it.id.value == selected }
    val items = listOf(
        ContextMenuItem(
            if (current == null) FontAwesomeIcons.Solid.Check else FontAwesomeIcons.Solid.VolumeUp,
            stringResource(Res.string.call_output_automatic),
        ) { onSelect(null) },
    ) + outputs.map { output ->
        ContextMenuItem(
            if (output == current) FontAwesomeIcons.Solid.Check else routeIcon(output.route),
            outputLabel(output),
        ) { onSelect(output.id) }
    }
    val openSheet = LocalOpenSheet.current
    val openActions = { openSheet { dismiss -> YapActionList(items, dismiss) } }
    CallControl(
        routeIcon(current?.route),
        stringResource(Res.string.call_output),
        openActions,
        CallControlStyle.Neutral,
        size = size,
    )
}

/** How the GUI names a speaker: a phone's built-in outputs by their route, the rest by the system's name. */
@Composable
fun outputLabel(device: MediaDevice): String = when (device.route) {
    AudioRoute.EARPIECE -> stringResource(Res.string.call_output_earpiece)
    AudioRoute.LOUDSPEAKER -> stringResource(Res.string.call_output_loudspeaker)
    AudioRoute.HEADSET -> device.label.ifBlank { stringResource(Res.string.call_output_headset) }
    AudioRoute.BLUETOOTH -> device.label.ifBlank { stringResource(Res.string.call_output_bluetooth) }
    null -> device.label
}

private fun routeIcon(route: AudioRoute?): ImageVector = when (route) {
    AudioRoute.EARPIECE -> FontAwesomeIcons.Solid.MobileAlt
    AudioRoute.HEADSET -> FontAwesomeIcons.Solid.Headphones
    AudioRoute.BLUETOOTH -> FontAwesomeIcons.Brands.BluetoothB
    AudioRoute.LOUDSPEAKER, null -> FontAwesomeIcons.Solid.VolumeUp
}
