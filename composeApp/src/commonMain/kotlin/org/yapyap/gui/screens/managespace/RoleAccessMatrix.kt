package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.state.RoleDraft
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.create_space_room_pin
import yapyap.composeapp.generated.resources.create_space_room_react
import yapyap.composeapp.generated.resources.create_space_room_speak
import yapyap.composeapp.generated.resources.create_space_room_visible
import yapyap.composeapp.generated.resources.create_space_room_write
import yapyap.composeapp.generated.resources.manage_space_permissions
import yapyap.composeapp.generated.resources.space_access_listen
import yapyap.composeapp.generated.resources.space_access_pin
import yapyap.composeapp.generated.resources.space_access_react
import yapyap.composeapp.generated.resources.space_access_see
import yapyap.composeapp.generated.resources.space_access_speak
import yapyap.composeapp.generated.resources.space_access_write
import yapyap.composeapp.generated.resources.space_role_no_rooms

private val COLUMN_WIDTH = 72.dp

/** A switch column: the [bit] it sets, its always-visible [header] and the longer [tooltip] of its switches. */
internal class AccessColumn(val bit: AccessBit, val header: StringResource, val tooltip: StringResource)

internal val TEXT_COLUMNS = listOf(
    AccessColumn(AccessBit.READ, Res.string.space_access_see, Res.string.create_space_room_visible),
    AccessColumn(AccessBit.WRITE, Res.string.space_access_write, Res.string.create_space_room_write),
    AccessColumn(AccessBit.REACT, Res.string.space_access_react, Res.string.create_space_room_react),
    AccessColumn(AccessBit.PIN, Res.string.space_access_pin, Res.string.create_space_room_pin),
)

internal val VOICE_COLUMNS = listOf(
    AccessColumn(AccessBit.READ, Res.string.space_access_listen, Res.string.create_space_room_visible),
    AccessColumn(AccessBit.WRITE, Res.string.space_access_speak, Res.string.create_space_room_speak),
)

/**
 * What [role] may do in each room of the space: a row per room with a switch per bit under column headers that are
 * always visible, text rooms (See, Write, React, Pin) and voice rooms (Listen, Speak) each under their own header.
 * The switches follow the See rule of [draft]: Write, React and Pin are off and disabled in a room nobody sees.
 */
@Composable
internal fun RoleAccessMatrix(
    role: RoleDraft,
    draft: SpaceDraft,
    onDraft: (SpaceDraft) -> Unit,
    rooms: List<RoomListItem>,
    enabled: Boolean,
) {
    val colors = yapColors
    PaneTitle(stringResource(Res.string.manage_space_permissions))
    if (rooms.isEmpty()) {
        BasicText(stringResource(Res.string.space_role_no_rooms), style = yapType.bodySm.copy(color = colors.textMuted))
    }
    val (voice, text) = rooms.partition { it.details.type == RoomType.VOICE_CHANNEL }
    AccessGroup(text, TEXT_COLUMNS, role, draft, onDraft, enabled)
    AccessGroup(voice, VOICE_COLUMNS, role, draft, onDraft, enabled)
}

@Composable
private fun AccessGroup(
    rooms: List<RoomListItem>,
    columns: List<AccessColumn>,
    role: RoleDraft,
    draft: SpaceDraft,
    onDraft: (SpaceDraft) -> Unit,
    enabled: Boolean,
) {
    if (rooms.isEmpty()) return
    val colors = yapColors
    Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f))
            columns.forEach { column ->
                Box(Modifier.width(COLUMN_WIDTH), contentAlignment = Alignment.Center) {
                    BasicText(
                        stringResource(column.header),
                        style = yapType.bodyXs.copy(color = colors.textMuted),
                        maxLines = 1,
                    )
                }
            }
        }
        rooms.forEach { room ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    room.title,
                    style = yapType.bodyMdMedium.copy(color = colors.textDefault),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                columns.forEach { column ->
                    Box(Modifier.width(COLUMN_WIDTH), contentAlignment = Alignment.Center) {
                        YapSwitch(
                            checked = column.bit in role.bits(room.details.roomId),
                            onCheckedChange = { on ->
                                onDraft(
                                    draft.withBit(
                                        role.roleId,
                                        room.details.roomId,
                                        column.bit,
                                        on
                                    )
                                )
                            },
                            enabled = enabled && draft.bitEnabled(role.roleId, room.details.roomId, column.bit),
                            label = stringResource(column.tooltip),
                        )
                    }
                }
            }
        }
    }
}
