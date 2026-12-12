package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronRight
import compose.icons.fontawesomeicons.solid.EllipsisH
import compose.icons.fontawesomeicons.solid.Eye
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.Hashtag
import compose.icons.fontawesomeicons.solid.Lock
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.UserPlus
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoomItem
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_live
import yapyap.composeapp.generated.resources.desc_new_space_room
import yapyap.composeapp.generated.resources.desc_room_menu
import yapyap.composeapp.generated.resources.desc_space_invite
import yapyap.composeapp.generated.resources.roomlist_mention_badge
import yapyap.composeapp.generated.resources.space_archived
import yapyap.composeapp.generated.resources.space_hide_hidden
import yapyap.composeapp.generated.resources.space_pane_empty
import yapyap.composeapp.generated.resources.space_room_hide
import yapyap.composeapp.generated.resources.space_room_mute
import yapyap.composeapp.generated.resources.space_room_unhide
import yapyap.composeapp.generated.resources.space_room_unmute
import yapyap.composeapp.generated.resources.space_section_text
import yapyap.composeapp.generated.resources.space_section_voice
import yapyap.composeapp.generated.resources.space_show_hidden

/** What a space pane asks of the shell. */
class SpacePaneActions(
    val onSelect: (RoomId) -> Unit,
    val onOpenProfile: (SpaceId) -> Unit,
    val onInvite: (SpaceId) -> Unit,
    val onNewRoom: (SpaceId) -> Unit,
    val onToggleMuted: (RoomId) -> Unit,
    val onToggleHidden: (RoomId) -> Unit,
)

/** A section of one space's pane, the key of its folded state. */
data class SpaceSectionKey(val spaceId: SpaceId, val section: RoomSection)

/** Which sections the user folded and which spaces show their hidden rooms; per window, never saved. */
class SpacesViewState {
    var folded by mutableStateOf(emptySet<SpaceSectionKey>())
    var revealed by mutableStateOf(emptySet<SpaceId>())
}

private val ROOM_INDENT = 12.dp
private val HEADER_HEIGHT = 48.dp

/**
 * The left pane of an open space: its name (opening the space's profile), an invite button for whoever may invite and,
 * for admins, a new-room button, then the
 * rooms in a text and a voice section. Rooms are muted or hidden from a menu, never left (R9).
 */
@Composable
fun SpacePane(
    space: SpaceListItem,
    selectedId: RoomId?,
    liveCallRooms: Set<RoomId>,
    state: SpacesViewState,
    actions: SpacePaneActions,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val spaceId = space.details.spaceId
    val revealed = spaceId in state.revealed
    val hiddenCount = space.rooms.count { it.hidden }
    Column(modifier.fillMaxSize().background(colors.bgApp)) {
        SpacePaneHeader(space, actions)
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp)) {
            val sections =
                RoomSection.entries.map { it to sectionRooms(space, it).filter { room -> revealed || !room.hidden } }
            sections.filter { (_, rooms) -> rooms.isNotEmpty() }.forEach { (section, rooms) ->
                val key = SpaceSectionKey(spaceId, section)
                val folded = key in state.folded
                item(key = "section:${spaceId.roomId.value}:$section") {
                    SectionHeader(section, folded) {
                        state.folded = if (folded) state.folded - key else state.folded + key
                    }
                }
                if (!folded) {
                    rooms.forEach { room ->
                        item(key = "space-room:${roomKey(room.item.details.roomId)}") {
                            SpaceRoomRow(
                                room = room,
                                selected = room.item.details.roomId == selectedId,
                                liveCall = room.item.details.roomId in liveCallRooms,
                                actions = actions,
                            )
                        }
                    }
                }
            }
            if (sections.all { (_, rooms) -> rooms.isEmpty() }) {
                item(key = "space-empty") {
                    BasicText(
                        stringResource(Res.string.space_pane_empty),
                        style = yapType.bodySm.copy(color = colors.textMuted),
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            if (hiddenCount > 0) {
                item(key = "space-hidden") {
                    BasicText(
                        if (revealed) stringResource(Res.string.space_hide_hidden)
                        else stringResource(Res.string.space_show_hidden, hiddenCount),
                        style = yapType.bodyXs.copy(color = colors.textMuted),
                        modifier = Modifier.fillMaxWidth()
                            .clickable {
                                state.revealed = if (revealed) state.revealed - spaceId else state.revealed + spaceId
                            }
                            .padding(start = ROOM_INDENT, top = 8.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SpacePaneHeader(space: SpaceListItem, actions: SpacePaneActions) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().height(HEADER_HEIGHT).padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).fillMaxSize().clickable { actions.onOpenProfile(space.details.spaceId) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                space.details.name,
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (space.details.archived) {
                Icon(
                    FontAwesomeIcons.Solid.Lock,
                    stringResource(Res.string.space_archived),
                    Modifier.padding(start = 6.dp).size(10.dp),
                    colors.iconMuted,
                )
            }
        }
        if (space.canInvite) {
            YapIconButton(
                FontAwesomeIcons.Solid.UserPlus,
                stringResource(Res.string.desc_space_invite),
                { actions.onInvite(space.details.spaceId) },
                size = 14.dp,
                tint = colors.textMuted,
                padding = 6.dp,
            )
        }
        if (space.canCreateRooms && !space.details.archived) {
            YapIconButton(
                FontAwesomeIcons.Solid.Plus,
                stringResource(Res.string.desc_new_space_room),
                { actions.onNewRoom(space.details.spaceId) },
                size = 14.dp,
                tint = colors.textMuted,
                padding = 6.dp,
            )
        }
    }
}

@Composable
private fun SectionHeader(section: RoomSection, folded: Boolean, onToggle: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).clickable { onToggle() }
            .padding(start = ROOM_INDENT, top = 14.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            when (section) {
                RoomSection.Text -> stringResource(Res.string.space_section_text)
                RoomSection.Voice -> stringResource(Res.string.space_section_voice)
            }.uppercase(),
            style = yapType.headingXs.copy(color = colors.textMuted),
        )
        Spacer(Modifier.width(6.dp))
        Icon(
            if (folded) FontAwesomeIcons.Solid.ChevronRight else FontAwesomeIcons.Solid.ChevronDown,
            null,
            Modifier.size(9.dp),
            colors.iconMuted,
        )
    }
}

/** A linked room: a voice room shows the call icon while it is live, a text room never does. */
@Composable
private fun SpaceRoomRow(room: SpaceRoomItem, selected: Boolean, liveCall: Boolean, actions: SpacePaneActions) {
    val colors = yapColors
    val item = room.item
    val roomId = item.details.roomId
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    val bg = when {
        selected -> colors.modActive
        hovered -> colors.modHover
        else -> Color.Transparent
    }
    val voice = item.details.type == RoomType.VOICE_CHANNEL
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(bg)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, enabled = item.openable) {
                    actions.onSelect(roomId)
                }
                .onSecondaryPress {
                    menuAt = IntOffset(it.x.toInt(), it.y.toInt())
                    true
                }
                .padding(start = ROOM_INDENT, end = 4.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(8.dp), contentAlignment = Alignment.Center) {
                if (item.unread && !item.muted) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(colors.textStrong))
                }
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                if (voice) FontAwesomeIcons.Solid.VolumeUp else FontAwesomeIcons.Solid.Hashtag,
                null,
                Modifier.size(14.dp),
                colors.iconMuted,
            )
            Spacer(Modifier.width(8.dp))
            BasicText(
                item.title,
                style = yapType.bodySmMedium.copy(
                    color = when {
                        item.muted -> colors.textMuted
                        item.unread || selected -> colors.textStrong
                        else -> colors.textSubtle
                    },
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (room.access.archived) {
                Icon(
                    FontAwesomeIcons.Solid.Lock,
                    stringResource(Res.string.space_archived),
                    Modifier.padding(horizontal = 4.dp).size(10.dp),
                    colors.iconMuted,
                )
            }
            if (item.muted) {
                Icon(
                    FontAwesomeIcons.Solid.VolumeMute,
                    null,
                    Modifier.padding(horizontal = 4.dp).size(10.dp),
                    colors.iconMuted
                )
            }
            if (voice && liveCall) {
                Icon(
                    FontAwesomeIcons.Solid.VolumeUp,
                    stringResource(Res.string.call_live),
                    Modifier.padding(horizontal = 4.dp).size(14.dp),
                    colors.positive,
                )
            }
            if (item.mentionDot && !item.muted) {
                Box(Modifier.clip(CircleShape).background(colors.danger).padding(horizontal = 7.dp, vertical = 2.dp)) {
                    BasicText(
                        stringResource(Res.string.roomlist_mention_badge),
                        style = yapType.bodyXs.copy(color = colors.textStrong),
                    )
                }
            }
            if (hovered || selected) {
                YapIconButton(
                    FontAwesomeIcons.Solid.EllipsisH,
                    stringResource(Res.string.desc_room_menu),
                    { menuAt = IntOffset(0, 0) },
                    size = 12.dp,
                    tint = colors.textMuted,
                    padding = 4.dp,
                )
            }
        }
        menuAt?.let { at ->
            YapContextMenu(
                offset = at,
                items = listOf(
                    ContextMenuItem(
                        if (item.muted) FontAwesomeIcons.Solid.Bell else FontAwesomeIcons.Solid.VolumeMute,
                        stringResource(if (item.muted) Res.string.space_room_unmute else Res.string.space_room_mute),
                        onClick = { actions.onToggleMuted(roomId) },
                    ),
                    ContextMenuItem(
                        if (room.hidden) FontAwesomeIcons.Solid.Eye else FontAwesomeIcons.Solid.EyeSlash,
                        stringResource(if (room.hidden) Res.string.space_room_unhide else Res.string.space_room_hide),
                        onClick = { actions.onToggleHidden(roomId) },
                    ),
                ),
                onDismiss = { menuAt = null },
            )
        }
    }
}
