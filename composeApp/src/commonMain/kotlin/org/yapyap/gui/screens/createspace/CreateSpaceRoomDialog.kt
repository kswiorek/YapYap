package org.yapyap.gui.screens.createspace

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.screens.managespace.TEXT_COLUMNS
import org.yapyap.gui.screens.managespace.VOICE_COLUMNS
import org.yapyap.gui.state.AccessToggles
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_space_room_access
import yapyap.composeapp.generated.resources.create_space_room_name_hint
import yapyap.composeapp.generated.resources.create_space_room_text
import yapyap.composeapp.generated.resources.create_space_room_title
import yapyap.composeapp.generated.resources.create_space_room_voice

/**
 * Creates a room in a space: a name, a text or voice type, and the default access every member holds. Without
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
    // A voice room holds READ and WRITE (listen and speak) only, which its columns reflect.
    val columns = if (type == RoomType.VOICE_CHANNEL) VOICE_COLUMNS else TEXT_COLUMNS
    YapFormDialog(
        title = stringResource(Res.string.create_space_room_title),
        confirmLabel = stringResource(Res.string.common_create),
        confirmIcon = FontAwesomeIcons.Solid.Plus,
        confirmEnabled = name.isNotBlank() && !creating,
        onConfirm = {
            onCreate(name.trim(), type, bits.filterTo(LinkedHashSet()) { bit -> columns.any { it.bit == bit } })
        },
        onDismiss = onDismiss,
    ) {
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
        columns.forEach { column ->
            BitRow(
                stringResource(column.tooltip),
                column.bit in bits,
                enabled = AccessToggles.enabled(bits, column.bit),
            ) { bits = AccessToggles.toggled(bits, column.bit, it) }
        }
    }
}

@Composable
private fun BitRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, style = yapType.bodyMd.copy(color = yapColors.textDefault), modifier = Modifier.weight(1f))
        YapSwitch(checked, onChange, enabled = enabled)
    }
}
