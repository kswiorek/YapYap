package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Archive
import compose.icons.fontawesomeicons.solid.ArrowLeft
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.BoxOpen
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.Thumbtack
import compose.icons.fontawesomeicons.solid.Users
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.StatusAvatar
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.components.yapTouchTarget
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomListView
import org.yapyap.gui.state.RoomMenuOption
import org.yapyap.gui.state.isGroupRoom
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.state.roomMenuOptions
import org.yapyap.gui.state.unreadArchivedCount
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_live
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.desc_new_room
import yapyap.composeapp.generated.resources.room_menu_archive
import yapyap.composeapp.generated.resources.room_menu_leave
import yapyap.composeapp.generated.resources.room_menu_mute
import yapyap.composeapp.generated.resources.room_menu_pin
import yapyap.composeapp.generated.resources.room_menu_unarchive
import yapyap.composeapp.generated.resources.room_menu_unmute
import yapyap.composeapp.generated.resources.room_menu_unpin
import yapyap.composeapp.generated.resources.room_muted
import yapyap.composeapp.generated.resources.room_pinned
import yapyap.composeapp.generated.resources.room_self_hint
import yapyap.composeapp.generated.resources.roomlist_archived
import yapyap.composeapp.generated.resources.roomlist_blocked
import yapyap.composeapp.generated.resources.roomlist_blocked_empty
import yapyap.composeapp.generated.resources.roomlist_blocked_hint
import yapyap.composeapp.generated.resources.roomlist_dm
import yapyap.composeapp.generated.resources.roomlist_empty_action
import yapyap.composeapp.generated.resources.roomlist_empty_title
import yapyap.composeapp.generated.resources.roomlist_gap_preview
import yapyap.composeapp.generated.resources.roomlist_member_count
import yapyap.composeapp.generated.resources.roomlist_requests
import yapyap.composeapp.generated.resources.roomlist_requests_empty
import yapyap.composeapp.generated.resources.roomlist_requests_hint
import yapyap.composeapp.generated.resources.roomlist_search_hint
import yapyap.composeapp.generated.resources.roomlist_sent_file
import yapyap.composeapp.generated.resources.roomlist_unsupported

private const val PREVIEW_MAX_CHARS = 80

/** The find button with the space around it: as tall as the chat's header, so the lines under the two meet. */
private val FIND_HEIGHT = 49.dp
private val COMPACT_FIND_HEIGHT = 64.dp

/** A room row on a Compact window (a phone): a touch-sized row with a larger avatar and text. */
private val COMPACT_ROW_HEIGHT = 64.dp
private val COMPACT_AVATAR = 40.dp
private val AVATAR = 32.dp

/** The texts of a view that takes the pane in place of Main: its name (also the Main list's entry), what it holds, and its empty state. */
private class ViewText(val title: StringResource, val hint: StringResource, val empty: StringResource)

private fun viewText(view: RoomListView): ViewText? = when (view) {
    // The archived rooms are a section of the Main list.
    RoomListView.MAIN, RoomListView.ARCHIVED -> null
    RoomListView.REQUESTS -> ViewText(Res.string.roomlist_requests, Res.string.roomlist_requests_hint, Res.string.roomlist_requests_empty)
    RoomListView.BLOCKED -> ViewText(Res.string.roomlist_blocked, Res.string.roomlist_blocked_hint, Res.string.roomlist_blocked_empty)
}

/** An entry of the Main list to another [view]; [count] is what its badge says, none for zero. */
class RoomListEntry(val view: RoomListView, val count: Int)

/** What the menu of a room in the list does; archiving and leaving ask first where there is something to ask. */
class RoomListActions(
    val onSetPinned: (RoomId, Boolean) -> Unit,
    val onSetMuted: (RoomId, Boolean) -> Unit,
    val onArchive: (RoomId) -> Unit,
    val onUnarchive: (RoomId) -> Unit,
    val onLeave: (RoomId) -> Unit,
)

@Composable
private fun roomMenuItems(roomId: RoomId, options: List<RoomMenuOption>, actions: RoomListActions): List<ContextMenuItem> =
    options.map { option ->
        when (option) {
            RoomMenuOption.PIN -> ContextMenuItem(
                FontAwesomeIcons.Solid.Thumbtack, stringResource(Res.string.room_menu_pin),
            ) { actions.onSetPinned(roomId, true) }

            RoomMenuOption.UNPIN -> ContextMenuItem(
                FontAwesomeIcons.Solid.Thumbtack, stringResource(Res.string.room_menu_unpin),
            ) { actions.onSetPinned(roomId, false) }

            RoomMenuOption.MUTE -> ContextMenuItem(
                FontAwesomeIcons.Solid.VolumeMute, stringResource(Res.string.room_menu_mute),
            ) { actions.onSetMuted(roomId, true) }

            RoomMenuOption.UNMUTE -> ContextMenuItem(
                FontAwesomeIcons.Solid.Bell, stringResource(Res.string.room_menu_unmute),
            ) { actions.onSetMuted(roomId, false) }

            RoomMenuOption.ARCHIVE -> ContextMenuItem(
                FontAwesomeIcons.Solid.Archive, stringResource(Res.string.room_menu_archive),
            ) { actions.onArchive(roomId) }

            RoomMenuOption.UNARCHIVE -> ContextMenuItem(
                FontAwesomeIcons.Solid.BoxOpen, stringResource(Res.string.room_menu_unarchive),
            ) { actions.onUnarchive(roomId) }

            RoomMenuOption.LEAVE -> ContextMenuItem(
                FontAwesomeIcons.Solid.SignOutAlt, stringResource(Res.string.room_menu_leave), danger = true,
            ) { actions.onLeave(roomId) }
        }
    }

/**
 * The Home room list pane: search entry, then the [items] of [view] under a header with a new-room button; touch-sized
 * on Compact. On Main, [entries] open the other views, which have a back row instead, and the [archived] rooms are a
 * section at the end that folds. A right click or a long press on a room opens its menu.
 */
@Composable
fun RoomList(
    view: RoomListView,
    onView: (RoomListView) -> Unit,
    entries: List<RoomListEntry>,
    items: List<RoomListItem>,
    archived: List<RoomListItem>,
    archivedOpen: Boolean,
    onToggleArchived: () -> Unit,
    selectedId: RoomId?,
    localId: AccountId?,
    availability: Map<AccountId, AvailabilityLabel>,
    onSelect: (RoomId) -> Unit,
    actions: RoomListActions,
    onNewRoom: () -> Unit,
    onFind: () -> Unit,
    modifier: Modifier = Modifier,
    /** Rooms with a live call: their rows show a call icon. */
    liveCallRooms: Set<RoomId> = emptySet(),
) {
    val colors = yapColors
    val compact = LocalWidthClass.current == WidthClass.Compact
    val other = viewText(view)
    val roomRow: @Composable (RoomListItem) -> Unit = { item ->
        val roomId = item.details.roomId
        val options = roomMenuOptions(item, localId, LocalReadOnly.current)
        YapActionMenuArea(
            items = roomMenuItems(roomId, options, actions),
            modifier = Modifier.fillMaxWidth(),
            enabled = options.isNotEmpty(),
        ) {
            RoomRow(
                item = item,
                liveCall = roomId in liveCallRooms,
                selected = roomId == selectedId,
                localId = localId,
                availability = availability,
                onClick = { onSelect(roomId) },
                compact = compact,
            )
        }
    }
    // Fills the pane: fixed search and section header, weight(1f) list.
    Column(
        modifier.fillMaxSize().background(colors.bgApp),
    ) {
        // Opens the quick switcher.
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (compact) COMPACT_FIND_HEIGHT else FIND_HEIGHT)
                .padding(8.dp)
                .yapClickable(role = Role.Button, resting = colors.modSubtle) { onFind() },
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                stringResource(Res.string.roomlist_search_hint),
                style = yapType.bodySmMedium.copy(color = colors.textSubtle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp)) {
            if (other == null) {
                entries.forEach { entry ->
                    val title = viewText(entry.view)?.title ?: return@forEach
                    item(key = "entry-${entry.view.name}") {
                        ViewEntry(stringResource(title), entry.count, compact) { onView(entry.view) }
                    }
                }
            } else {
                item(key = "view-header") {
                    ViewHeader(
                        title = stringResource(other.title),
                        hint = stringResource(other.hint),
                        compact = compact,
                        onBack = { onView(RoomListView.MAIN) },
                    )
                }
            }
            if (other == null) item(key = "dm-header") {
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        stringResource(Res.string.roomlist_dm).uppercase(),
                        style = yapType.headingXs.copy(color = colors.textMuted),
                        modifier = Modifier.weight(1f),
                    )
                    if (!LocalReadOnly.current) {
                        YapIconButton(
                            FontAwesomeIcons.Solid.Plus,
                            stringResource(Res.string.desc_new_room),
                            onNewRoom,
                            size = 16.dp,
                            tint = colors.textMuted,
                            padding = if (compact) 16.dp else 4.dp,
                        )
                    }
                }
            }
            if (items.isEmpty() && other != null) {
                item(key = "view-empty") {
                    BasicText(
                        stringResource(other.empty),
                        style = yapType.bodySm.copy(color = colors.textMuted),
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            items(items, key = { roomKey(it.details.roomId) }) { roomRow(it) }
            // The account's own room is always there and is no conversation.
            if (other == null && items.none { it.details.type != RoomType.SELF }) {
                item(key = "dm-empty") {
                    Column {
                        BasicText(
                            stringResource(Res.string.roomlist_empty_title),
                            style = yapType.headingSm.copy(color = colors.textSubtle),
                            modifier = Modifier.padding(16.dp),
                        )
                        if (!LocalReadOnly.current) {
                            YapButton(
                                stringResource(Res.string.roomlist_empty_action),
                                onClick = onNewRoom,
                                variant = YapButtonVariant.Secondary,
                                modifier = Modifier.padding(horizontal = 8.dp),
                                icon = FontAwesomeIcons.Solid.Plus,
                            )
                        }
                    }
                }
            }
            if (other == null && archived.isNotEmpty()) {
                item(key = "archived-header") {
                    ArchivedHeader(folded = !archivedOpen, unread = unreadArchivedCount(archived), onToggle = onToggleArchived)
                }
                if (archivedOpen) items(archived, key = { roomKey(it.details.roomId) }) { roomRow(it) }
            }
        }
    }
}

/** The header of the archived rooms, which folds them; while folded it says how many of them are [unread]. */
@Composable
private fun ArchivedHeader(folded: Boolean, unread: Int, onToggle: () -> Unit) {
    Row(
        // The gap above stays outside the highlight, which is even around the text.
        Modifier.fillMaxWidth().padding(top = 4.dp).yapTouchTarget()
            .yapClickable(role = Role.Button, onClick = onToggle)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionLabel(stringResource(Res.string.roomlist_archived), folded, Modifier.weight(1f))
        if (folded && unread > 0) CountBadge(unread)
    }
}

/** An entry of the Main list that opens another view of the rooms, with a [count] unless it is zero. */
@Composable
private fun ViewEntry(title: String, count: Int, compact: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = if (compact) COMPACT_ROW_HEIGHT else 40.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            title,
            style = (if (compact) yapType.bodyMdMedium else yapType.bodySmMedium).copy(color = colors.textSubtle),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count > 0) CountBadge(count)
    }
}

@Composable
private fun CountBadge(count: Int) {
    Box(Modifier.clip(CircleShape).background(yapColors.modSubtle).padding(horizontal = 8.dp, vertical = 2.dp)) {
        BasicText(count.toString(), style = yapType.bodyXs.copy(color = yapColors.textStrong))
    }
}

/** The top of a view other than Main: back to the Main list, the view's name and what it holds. */
@Composable
private fun ViewHeader(title: String, hint: String, compact: Boolean, onBack: () -> Unit) {
    val colors = yapColors
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else 36.dp)
                .clip(RoundedCornerShape(YapRadius.sm))
                .clickable(role = Role.Button, onClick = onBack)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(FontAwesomeIcons.Solid.ArrowLeft, stringResource(Res.string.desc_back), Modifier.size(14.dp), colors.iconDefault)
            Spacer(Modifier.width(12.dp))
            BasicText(title, style = yapType.bodyMdMedium.copy(color = colors.textStrong), maxLines = 1)
        }
        BasicText(
            hint,
            style = yapType.bodyXs.copy(color = colors.textMuted),
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

/** One room of a list: avatar, title, latest message, unread dot, pin, mute, live call and mention badge; the sidebar and the inbox use it. */
@Composable
fun RoomRow(
    item: RoomListItem,
    liveCall: Boolean,
    selected: Boolean,
    localId: AccountId?,
    availability: Map<AccountId, AvailabilityLabel>,
    onClick: () -> Unit,
    compact: Boolean,
) {
    val colors = yapColors
    val avatar = if (compact) COMPACT_AVATAR else AVATAR
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg = when {
        selected -> colors.modActive
        hovered -> colors.modHover
        else -> Color.Transparent
    }
    val isGroup = isGroupRoom(item.details.type)
    val own = item.details.type == RoomType.SELF
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) COMPACT_ROW_HEIGHT else 0.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, enabled = item.openable) { onClick() }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(8.dp), contentAlignment = Alignment.Center) {
            if (item.unread && !item.muted) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(colors.textStrong))
            }
        }
        val otherId = item.details.directAccount
        if (own && localId != null) {
            YapAvatar(localId, LocalReferenceNames.current.accountName(localId).orEmpty(), size = avatar)
        } else if (isGroup || otherId == null) {
            val others = item.details.members
                .filter { it.status == RoomMemberStatus.ACTIVE && it.accountId != localId }
                .map { it.accountId }
            GroupAvatar(others, item.title, bg.compositeOver(colors.bgApp), avatar)
        } else {
            val online = availability[otherId]?.let { it == AvailabilityLabel.ONLINE }
            StatusAvatar(otherId, item.title, online, avatar, 12.dp)
        }
        Spacer(Modifier.width(if (compact) 12.dp else 8.dp))
        Column(Modifier.weight(1f)) {
            RoomTitle(
                item.title,
                item.memberTitled,
                (if (compact) yapType.bodyMdMedium else yapType.bodySmMedium).copy(
                    color = when {
                        item.muted -> colors.textMuted
                        item.unread || selected -> colors.textStrong
                        else -> colors.textSubtle
                    },
                ),
            )
            val previewText = if (!item.openable) {
                stringResource(Res.string.roomlist_unsupported)
            } else when (val p = item.preview?.item) {
                is MessageDisplayItem.Text -> p.attachments.firstOrNull()
                    ?.takeIf { p.text.isEmpty() }
                    ?.let { stringResource(Res.string.roomlist_sent_file, it.fileName) }
                    ?: DiscordMarkdownTransformer.stripToPlain(p.text, LocalReferenceNames.current)

                is MessageDisplayItem.Unreadable -> stringResource(Res.string.chat_unreadable_message)
                is MessageDisplayItem.Gap -> stringResource(Res.string.roomlist_gap_preview)
                // Never a preview: the core keeps call log lines out of previews.
                is MessageDisplayItem.Call -> ""
                null -> if (isGroup) {
                    pluralStringResource(
                        Res.plurals.roomlist_member_count,
                        item.details.members.size,
                        item.details.members.size,
                    )
                } else if (own) {
                    stringResource(Res.string.room_self_hint)
                } else {
                    ""
                }
            }
            BasicText(
                previewText.take(PREVIEW_MAX_CHARS),
                style = (if (compact) yapType.bodySm else yapType.bodyXs).copy(
                    color = if (item.unread) colors.textDefault else colors.textMuted,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
        if (item.pinned) RowMark(FontAwesomeIcons.Solid.Thumbtack, stringResource(Res.string.room_pinned))
        if (item.muted) RowMark(FontAwesomeIcons.Solid.VolumeMute, stringResource(Res.string.room_muted))
        if (liveCall) {
            Icon(
                FontAwesomeIcons.Solid.VolumeUp,
                stringResource(Res.string.call_live),
                Modifier.padding(horizontal = 4.dp).size(14.dp),
                colors.positive,
            )
        }
        if (!item.muted) MentionBadge(item.mentions, Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun RowMark(icon: ImageVector, description: String) =
    Icon(icon, description, Modifier.padding(horizontal = 4.dp).size(10.dp), yapColors.iconMuted)

@Composable
private fun GroupAvatar(others: List<AccountId>, title: String, ring: Color, size: Dp) {
    val names = LocalReferenceNames.current
    when (others.size) {
        1 -> YapAvatar(others[0], names.accountName(others[0]).orEmpty(), size = size)
        // Two members: both pictures, the second over the first behind a ring of the row's background.
        2 -> Box(Modifier.size(size)) {
            val small = size * PAIR_AVATAR_SCALE
            YapAvatar(others[0], names.accountName(others[0]).orEmpty(), Modifier.align(Alignment.TopStart), small)
            Box(
                Modifier.align(Alignment.BottomEnd).size(small + PAIR_RING * 2).clip(CircleShape).background(ring),
                contentAlignment = Alignment.Center,
            ) {
                YapAvatar(others[1], names.accountName(others[1]).orEmpty(), size = small)
            }
        }

        else -> Box(
            Modifier.size(size).clip(CircleShape).background(yapColors.bgAccent),
            contentAlignment = Alignment.Center,
        ) {
            if (others.isEmpty()) {
                val first = title.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
                BasicText(first, style = yapType.bodySmMedium.copy(color = yapColors.textStrong))
            } else {
                Icon(FontAwesomeIcons.Solid.Users, null, Modifier.size(size / 2), yapColors.textStrong)
            }
        }
    }
}

/** The size of each picture of a two-member group's avatar against the whole avatar. */
private const val PAIR_AVATAR_SCALE = 0.68f

/** The ring that separates the front picture of a two-member group's avatar from the back one. */
private val PAIR_RING = 2.dp
