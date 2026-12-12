package org.yapyap.gui.screens.createspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_space_room_access
import yapyap.composeapp.generated.resources.create_space_room_name_hint
import yapyap.composeapp.generated.resources.create_space_room_pin
import yapyap.composeapp.generated.resources.create_space_room_react
import yapyap.composeapp.generated.resources.create_space_room_speak
import yapyap.composeapp.generated.resources.create_space_room_text
import yapyap.composeapp.generated.resources.create_space_room_title
import yapyap.composeapp.generated.resources.create_space_room_visible
import yapyap.composeapp.generated.resources.create_space_room_voice
import yapyap.composeapp.generated.resources.create_space_room_write
import yapyap.composeapp.generated.resources.desc_close

private val DIALOG_MAX_WIDTH = 420.dp

/**
 * Creates a room in a space: a [name], a text or voice type, and the default access every member holds. Without
 * the visible-to-everyone switch only the admins are in the room. A voice room has no reactions or pins.
 */
@Composable
fun CreateSpaceRoomDialog(
    creating: Boolean,
    onDismiss: () -> Unit,
    onCreate: (name: String, type: RoomType, defaultRoleBits: Set<AccessBit>) -> Unit,
) {
    val colors = yapColors
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(RoomType.TEXT_CHANNEL) }
    var bits by remember { mutableStateOf(setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT)) }
    val voice = type == RoomType.VOICE_CHANNEL
    val canCreate = name.isNotBlank() && !creating
    fun create() {
        // A voice room holds READ and WRITE (listen and speak) only.
        if (canCreate) onCreate(name.trim(), type, if (voice) bits - AccessBit.REACT - AccessBit.PIN else bits)
    }
    ScrimOverlay(
        onDismiss = onDismiss,
        maxContentWidth = DIALOG_MAX_WIDTH,
        onConfirm = ::create,
        confirmEnabled = canCreate,
    ) {
        YapDialogCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    stringResource(Res.string.create_space_room_title),
                    style = yapType.headingXl.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f),
                )
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_close),
                    onDismiss,
                    size = 16.dp,
                    tint = colors.textMuted,
                    padding = 4.dp,
                )
            }
            Spacer(Modifier.height(12.dp))
            YapTextField(name, { name = it }, placeholder = stringResource(Res.string.create_space_room_name_hint))
            Spacer(Modifier.height(8.dp))
            YapChipChoice(
                options = listOf(
                    stringResource(Res.string.create_space_room_text) to RoomType.TEXT_CHANNEL,
                    stringResource(Res.string.create_space_room_voice) to RoomType.VOICE_CHANNEL,
                ),
                selected = type,
                onSelect = { type = it },
            )
            BasicText(
                stringResource(Res.string.create_space_room_access),
                style = yapType.headingXs.copy(color = colors.textMuted),
                modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
            )
            BitRow(stringResource(Res.string.create_space_room_visible), AccessBit.READ in bits) {
                bits = toggled(bits, AccessBit.READ, it)
            }
            BitRow(
                stringResource(if (voice) Res.string.create_space_room_speak else Res.string.create_space_room_write),
                AccessBit.WRITE in bits,
            ) { bits = toggled(bits, AccessBit.WRITE, it) }
            if (!voice) {
                BitRow(stringResource(Res.string.create_space_room_react), AccessBit.REACT in bits) {
                    bits = toggled(bits, AccessBit.REACT, it)
                }
                BitRow(stringResource(Res.string.create_space_room_pin), AccessBit.PIN in bits) {
                    bits = toggled(bits, AccessBit.PIN, it)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                YapButton(
                    stringResource(Res.string.common_cancel),
                    onClick = onDismiss,
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Times,
                )
                Spacer(Modifier.width(8.dp))
                YapButton(
                    stringResource(Res.string.common_create),
                    onClick = ::create,
                    enabled = canCreate,
                    icon = FontAwesomeIcons.Solid.Plus,
                )
            }
        }
    }
}

private fun toggled(bits: Set<AccessBit>, bit: AccessBit, on: Boolean): Set<AccessBit> =
    if (on) bits + bit else bits - bit

@Composable
private fun BitRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, style = yapType.bodyMd.copy(color = yapColors.textDefault), modifier = Modifier.weight(1f))
        YapSwitch(checked, onChange)
    }
}
