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
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.MobileAlt
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.YapActionList
import org.yapyap.media.AudioRoute
import org.yapyap.media.CameraFacing
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MediaDeviceKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_camera_back
import yapyap.composeapp.generated.resources.call_camera_front
import yapyap.composeapp.generated.resources.call_input_phone
import yapyap.composeapp.generated.resources.call_input_phone_use
import yapyap.composeapp.generated.resources.call_output
import yapyap.composeapp.generated.resources.call_output_automatic
import yapyap.composeapp.generated.resources.call_output_bluetooth
import yapyap.composeapp.generated.resources.call_output_earpiece
import yapyap.composeapp.generated.resources.call_output_headset
import yapyap.composeapp.generated.resources.call_output_loudspeaker

/**
 * A phone call's output beside its other controls: shows the chosen output, and a tap lists the outputs in a sheet
 * (automatic, then each one connected). With a headset or Bluetooth connected, the sheet also offers the phone's own
 * microphone in place of theirs. Draws nothing until the platform reports an output with a route.
 */
@Composable
fun AudioOutputControl(
    devices: List<MediaDevice>,
    selected: String?,
    onSelect: (MediaDeviceId?) -> Unit,
    microphone: String?,
    onMicrophone: (MediaDeviceId?) -> Unit,
    size: Dp,
) {
    val outputs = devices.filter { it.kind == MediaDeviceKind.SPEAKER && it.route != null }
    if (outputs.isEmpty()) return
    val current = outputs.firstOrNull { it.id.value == selected }
    val items = listOf<ContextMenuItem?>(
        ContextMenuItem(
            if (current == null) FontAwesomeIcons.Solid.Check else FontAwesomeIcons.Solid.VolumeUp,
            stringResource(Res.string.call_output_automatic),
        ) { onSelect(null) },
    ) + outputs.map { output ->
        ContextMenuItem(
            if (output == current) FontAwesomeIcons.Solid.Check else routeIcon(output.route),
            deviceLabel(output),
        ) { onSelect(output.id) }
    } + microphoneItems(devices, microphone, onMicrophone)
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

/** The phone's microphone as a switch below the outputs, where an output has one of its own. */
@Composable
private fun microphoneItems(
    devices: List<MediaDevice>,
    selected: String?,
    onSelect: (MediaDeviceId?) -> Unit,
): List<ContextMenuItem?> {
    val phone = devices.firstOrNull { it.kind == MediaDeviceKind.MIC } ?: return emptyList()
    if (devices.none { it.route == AudioRoute.HEADSET || it.route == AudioRoute.BLUETOOTH }) return emptyList()
    val on = selected == phone.id.value
    return listOf(
        null,
        ContextMenuItem(
            if (on) FontAwesomeIcons.Solid.Check else FontAwesomeIcons.Solid.Microphone,
            stringResource(Res.string.call_input_phone_use),
        ) { onSelect(if (on) null else phone.id) },
    )
}

/**
 * How the GUI names a device: a phone's built-in outputs, microphone and cameras by what they are, the rest by the
 * system's name.
 */
@Composable
fun deviceLabel(device: MediaDevice): String = when (device.facing) {
    CameraFacing.FRONT -> stringResource(Res.string.call_camera_front)
    CameraFacing.BACK -> stringResource(Res.string.call_camera_back)
    null -> if (device.kind == MediaDeviceKind.MIC) {
        device.label.ifBlank { stringResource(Res.string.call_input_phone) }
    } else {
        outputLabel(device)
    }
}

@Composable
private fun outputLabel(device: MediaDevice): String = when (device.route) {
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
