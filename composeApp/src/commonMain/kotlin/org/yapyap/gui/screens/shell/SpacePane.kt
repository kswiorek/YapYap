package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Archive
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.BoxOpen
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronRight
import compose.icons.fontawesomeicons.solid.EllipsisH
import compose.icons.fontawesomeicons.solid.Eye
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Hashtag
import compose.icons.fontawesomeicons.solid.Lock
import compose.icons.fontawesomeicons.solid.Pen
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.UserPlus
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.ReorderDrag
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomSlot
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoomTree
import org.yapyap.gui.state.SpaceTreeRow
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
import yapyap.composeapp.generated.resources.space_category_options
import yapyap.composeapp.generated.resources.space_category_rename
import yapyap.composeapp.generated.resources.space_hide_hidden
import yapyap.composeapp.generated.resources.space_leave
import yapyap.composeapp.generated.resources.space_menu
import yapyap.composeapp.generated.resources.space_pane_empty
import yapyap.composeapp.generated.resources.space_room_archive
import yapyap.composeapp.generated.resources.space_room_hide
import yapyap.composeapp.generated.resources.space_room_move_category
import yapyap.composeapp.generated.resources.space_room_mute
import yapyap.composeapp.generated.resources.space_room_unarchive
import yapyap.composeapp.generated.resources.space_room_unhide
import yapyap.composeapp.generated.resources.space_room_unmute
import yapyap.composeapp.generated.resources.space_show_hidden

/** What a space pane asks of the shell. */
class SpacePaneActions(
    val onSelect: (RoomId) -> Unit,
    val onOpenProfile: (SpaceId) -> Unit,
    val onInvite: (SpaceId) -> Unit,
    val onLeave: (SpaceId) -> Unit,
    val onNewRoom: (SpaceId) -> Unit,
    val onToggleMuted: (RoomId) -> Unit,
    val onToggleHidden: (RoomId) -> Unit,
    /** Puts a dragged room in its slot; the last argument runs when the attempt is over, written or not. */
    val onPlaceRoom: (RoomId, RoomSlot, () -> Unit) -> Unit,
    /** Moves a room to the end of a category (null: none); the last argument runs once it is written. */
    val onMoveToCategory: (RoomId, String?, () -> Unit) -> Unit,
    /** Renames a category on its rooms; the last argument runs once it is written. */
    val onRenameCategory: (String, String, () -> Unit) -> Unit,
    val onSetArchived: (RoomId, Boolean) -> Unit,
)

/** A category of one space's pane, the key of its folded state. */
data class SpaceSectionKey(val spaceId: SpaceId, val category: String)

/** Which categories the user folded, which spaces show their hidden and archived rooms; per window, never saved. */
class SpacesViewState {
    var folded by mutableStateOf(emptySet<SpaceSectionKey>())
    var revealed by mutableStateOf(emptySet<SpaceId>())
    var archivedOpen by mutableStateOf(emptySet<SpaceId>())
}

/** The dialog the pane has open, over the room or category it was opened on. */
private sealed interface PaneDialog {
    data class MoveRoom(val roomId: RoomId) : PaneDialog

    data class RenameCategory(val category: String) : PaneDialog
}

private val ROOM_INDENT = 12.dp
private val HEADER_HEIGHT = 48.dp

/**
 * The left pane of an open space: its name (opening the space's profile), an invite button for whoever may invite,
 * for admins a new-room button, and a menu with Leave space, then the room tree ([SpaceRoomTree]): the uncategorised rooms, then a collapsible
 * section per category, then the collapsed Archived section. Admins drag a room within and between categories, and
 * their room and category menus move, rename and archive; [busy] stops a second write meanwhile. Rooms are muted or
 * hidden from a menu, never left (R9).
 */
@Composable
fun SpacePane(
    space: SpaceListItem,
    selectedId: RoomId?,
    liveCallRooms: Set<RoomId>,
    busy: Boolean,
    state: SpacesViewState,
    actions: SpacePaneActions,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val spaceId = space.details.spaceId
    val revealed = spaceId in state.revealed
    val hiddenCount = space.rooms.count { it.hidden }
    val canEdit = space.canCreateRooms && !LocalReadOnly.current
    val tree = remember(space) { SpaceRoomTree.of(space) }
    val folded = state.folded.filter { it.spaceId == spaceId }.map { it.category }.toSet()
    val liveRows = tree.rows(folded, revealed)
    val archivedRooms = tree.archivedRooms(revealed)
    val archivedOpen = spaceId in state.archivedOpen
    // While a room is dragged, and until its drop is written, the rows are the drag's draft of the tree.
    var draft by remember(spaceId) { mutableStateOf<List<SpaceTreeRow>?>(null) }
    val rows = draft ?: liveRows
    val drag = remember { ReorderDrag<String>() }
    var dialog by remember(spaceId) { mutableStateOf<PaneDialog?>(null) }
    val currentRows by rememberUpdatedState(rows)
    val currentTree by rememberUpdatedState(tree)
    val currentActions by rememberUpdatedState(actions)
    Column(modifier.fillMaxSize().background(colors.bgApp)) {
        SpacePaneHeader(space, actions)
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp)) {
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is SpaceTreeRow.Header -> {
                        val key = SpaceSectionKey(spaceId, row.category)
                        val isFolded = key in state.folded
                        CategoryHeader(
                            name = row.category,
                            folded = isFolded,
                            canRename = canEdit,
                            onToggle = { state.folded = if (isFolded) state.folded - key else state.folded + key },
                            onRename = { dialog = PaneDialog.RenameCategory(row.category) },
                            modifier = Modifier.onSizeChanged { drag.report(row.key, it.height.toFloat()) },
                        )
                    }

                    is SpaceTreeRow.Room -> {
                        val roomId = row.item.details.roomId
                        val dragging = drag.dragged == row.key
                        SpaceRoomRow(
                            item = row.item,
                            selected = roomId == selectedId,
                            liveCall = roomId in liveCallRooms,
                            canEdit = canEdit,
                            spaceArchived = space.details.archived,
                            actions = actions,
                            onMoveToCategory = { dialog = PaneDialog.MoveRoom(roomId) },
                            modifier = Modifier
                                .onSizeChanged { drag.report(row.key, it.height.toFloat()) }
                                .zIndex(if (dragging) 1f else 0f)
                                .graphicsLayer {
                                    if (dragging) {
                                        translationY = drag.offset
                                        shadowElevation = 8.dp.toPx()
                                    }
                                }
                                .pointerInput(row.key, canEdit, busy) {
                                    if (!canEdit || busy) return@pointerInput
                                    detectDragGestures(
                                        onDragStart = {
                                            draft = currentRows
                                            drag.start(row.key)
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            val list = draft ?: return@detectDragGestures
                                            val step = drag.move(amount.y, list.map { it.key })
                                            if (step != 0) draft = swapped(list, row.key, step)
                                        },
                                        onDragEnd = {
                                            val list = draft
                                            drag.finish()
                                            if (list != null) {
                                                val slot = currentTree.slotOf(list, roomId)
                                                if (currentTree.place(roomId, slot).isEmpty()) draft = null
                                                else currentActions.onPlaceRoom(roomId, slot) { draft = null }
                                            }
                                        },
                                        onDragCancel = {
                                            draft = null
                                            drag.finish()
                                        },
                                    )
                                },
                        )
                    }
                }
            }
            if (rows.isEmpty() && archivedRooms.isEmpty()) {
                item(key = "space-empty") {
                    BasicText(
                        stringResource(Res.string.space_pane_empty),
                        style = yapType.bodySm.copy(color = colors.textMuted),
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            if (archivedRooms.isNotEmpty()) {
                item(key = "section:archived") {
                    SectionHeader(
                        stringResource(Res.string.space_archived),
                        folded = !archivedOpen,
                        onToggle = {
                            state.archivedOpen =
                                if (archivedOpen) state.archivedOpen - spaceId else state.archivedOpen + spaceId
                        },
                    )
                }
                if (archivedOpen) {
                    items(archivedRooms, key = { "space-room:${roomKey(it.details.roomId)}" }) { room ->
                        SpaceRoomRow(
                            item = room,
                            selected = room.details.roomId == selectedId,
                            liveCall = room.details.roomId in liveCallRooms,
                            canEdit = canEdit,
                            spaceArchived = space.details.archived,
                            actions = actions,
                            onMoveToCategory = { dialog = PaneDialog.MoveRoom(room.details.roomId) },
                        )
                    }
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
    when (val open = dialog) {
        null -> Unit
        is PaneDialog.MoveRoom -> MoveToCategoryDialog(
            categories = tree.categoryNames,
            current = tree.categoryOf(open.roomId),
            busy = busy,
            onDismiss = { dialog = null },
            onMove = { category -> actions.onMoveToCategory(open.roomId, category) { dialog = null } },
        )

        is PaneDialog.RenameCategory -> RenameCategoryDialog(
            current = open.category,
            busy = busy,
            onDismiss = { dialog = null },
            onRename = { name -> actions.onRenameCategory(open.category, name) { dialog = null } },
        )
    }
}

/** [rows] with the room [key] moved one place: [step] -1 up, 1 down. */
private fun swapped(rows: List<SpaceTreeRow>, key: String, step: Int): List<SpaceTreeRow> {
    val from = rows.indexOfFirst { it.key == key }
    val to = from + step
    if (from < 0 || to !in rows.indices) return rows
    return rows.toMutableList().apply {
        this[from] = rows[to]
        this[to] = rows[from]
    }
}

@Composable
private fun SpacePaneHeader(space: SpaceListItem, actions: SpacePaneActions) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().height(HEADER_HEIGHT).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f)
                .padding(end = 4.dp)
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(if (hovered) colors.modHover else Color.Transparent)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) {
                    actions.onOpenProfile(space.details.spaceId)
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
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
        val readOnly = LocalReadOnly.current
        if (space.canInvite && !readOnly) {
            YapIconButton(
                FontAwesomeIcons.Solid.UserPlus,
                stringResource(Res.string.desc_space_invite),
                { actions.onInvite(space.details.spaceId) },
                size = 14.dp,
                tint = colors.textMuted,
                padding = 6.dp,
            )
        }
        if (space.canCreateRooms && !space.details.archived && !readOnly) {
            YapIconButton(
                FontAwesomeIcons.Solid.Plus,
                stringResource(Res.string.desc_new_space_room),
                { actions.onNewRoom(space.details.spaceId) },
                size = 14.dp,
                tint = colors.textMuted,
                padding = 6.dp,
            )
        }
        // Leaving is the menu's only entry.
        if (!readOnly) {
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                YapIconButton(
                    FontAwesomeIcons.Solid.EllipsisH,
                    stringResource(Res.string.space_menu),
                    { menuOpen = true },
                    size = 14.dp,
                    tint = colors.textMuted,
                    padding = 6.dp,
                )
                if (menuOpen) {
                    YapContextMenu(
                        offset = IntOffset(0, 0),
                        items = listOf(
                            ContextMenuItem(
                                FontAwesomeIcons.Solid.SignOutAlt,
                                stringResource(Res.string.space_leave),
                                danger = true,
                                onClick = { actions.onLeave(space.details.spaceId) },
                            ),
                        ),
                        onDismiss = { menuOpen = false },
                    )
                }
            }
        }
    }
}

/** A category's header: its name folds the section; admins also get a menu with Rename category. */
@Composable
private fun CategoryHeader(
    name: String,
    folded: Boolean,
    canRename: Boolean,
    onToggle: () -> Unit,
    onRename: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) { onToggle() }
                .onSecondaryPress {
                    if (canRename) menuAt = IntOffset(it.x.toInt(), it.y.toInt())
                    canRename
                }
                .padding(start = ROOM_INDENT, top = 14.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel(name, folded, Modifier.weight(1f))
            if (canRename && hovered) {
                YapIconButton(
                    FontAwesomeIcons.Solid.EllipsisH,
                    stringResource(Res.string.space_category_options),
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
                        FontAwesomeIcons.Solid.Pen,
                        stringResource(Res.string.space_category_rename),
                        onClick = onRename,
                    ),
                ),
                onDismiss = { menuAt = null },
            )
        }
    }
}

@Composable
private fun SectionHeader(label: String, folded: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).clickable { onToggle() }
            .padding(start = ROOM_INDENT, top = 14.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionLabel(label, folded, Modifier.weight(1f))
    }
}

@Composable
private fun SectionLabel(label: String, folded: Boolean, modifier: Modifier = Modifier) {
    val colors = yapColors
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        BasicText(
            label.uppercase(),
            style = yapType.headingXs.copy(color = colors.textMuted),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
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

/**
 * A linked room: a voice room shows the call icon while it is live, a text room never does. For an admin ([canEdit])
 * the menu also moves the room to a category and archives it; an archived space's rooms are not archived on their own.
 */
@Composable
private fun SpaceRoomRow(
    item: RoomListItem,
    selected: Boolean,
    liveCall: Boolean,
    canEdit: Boolean,
    spaceArchived: Boolean,
    actions: SpacePaneActions,
    onMoveToCategory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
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
    Box(modifier.fillMaxWidth()) {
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
                items = buildList {
                    add(
                        ContextMenuItem(
                            if (item.muted) FontAwesomeIcons.Solid.Bell else FontAwesomeIcons.Solid.VolumeMute,
                            stringResource(if (item.muted) Res.string.space_room_unmute else Res.string.space_room_mute),
                            onClick = { actions.onToggleMuted(roomId) },
                        ),
                    )
                    add(
                        ContextMenuItem(
                            if (item.hidden) FontAwesomeIcons.Solid.Eye else FontAwesomeIcons.Solid.EyeSlash,
                            stringResource(if (item.hidden) Res.string.space_room_unhide else Res.string.space_room_hide),
                            onClick = { actions.onToggleHidden(roomId) },
                        ),
                    )
                    if (canEdit) {
                        add(null)
                        add(
                            ContextMenuItem(
                                FontAwesomeIcons.Solid.FolderOpen,
                                stringResource(Res.string.space_room_move_category),
                                onClick = onMoveToCategory,
                            ),
                        )
                        if (!spaceArchived) {
                            val archived = item.details.archived
                            add(
                                ContextMenuItem(
                                    if (archived) FontAwesomeIcons.Solid.BoxOpen else FontAwesomeIcons.Solid.Archive,
                                    stringResource(
                                        if (archived) Res.string.space_room_unarchive else Res.string.space_room_archive,
                                    ),
                                    onClick = { actions.onSetArchived(roomId, !archived) },
                                ),
                            )
                        }
                    }
                },
                onDismiss = { menuAt = null },
            )
        }
    }
}
