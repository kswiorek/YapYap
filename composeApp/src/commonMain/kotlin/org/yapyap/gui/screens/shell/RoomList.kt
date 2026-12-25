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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowLeft
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Users
import compose.icons.fontawesomeicons.solid.VolumeUp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.gui.state.isGroupRoom
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_live
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.desc_new_room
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

/** The texts of a view other than Main: its name (also the Main list's entry), what it holds, and its empty state. */
private class ViewText(val title: StringResource, val hint: StringResource, val empty: StringResource)

private fun viewText(view: RoomPlacement): ViewText? = when (view) {
    RoomPlacement.MAIN, RoomPlacement.HIDDEN -> null
    RoomPlacement.OTHERS -> ViewText(Res.string.roomlist_requests, Res.string.roomlist_requests_hint, Res.string.roomlist_requests_empty)
    RoomPlacement.BLOCKED -> ViewText(Res.string.roomlist_blocked, Res.string.roomlist_blocked_hint, Res.string.roomlist_blocked_empty)
}

/**
 * The Home room list pane: search entry, then the standalone rooms placed in [view] (Main, or the message requests
 * or blocked rooms the other placements keep apart; never hidden) under a header with a new-room button;
 * touch-sized on Compact. On Main, entries with a count open the message requests and the blocked rooms ([items] is
 * then that view's rooms); the other views have a back row instead.
 */
@Composable
fun RoomList(
    view: RoomPlacement,
    onView: (RoomPlacement) -> Unit,
    requestCount: Int,
    blockedCount: Int,
    items: List<RoomListItem>,
    selectedId: RoomId?,
    localId: AccountId?,
    availability: Map<AccountId, AvailabilityLabel>,
    onSelect: (RoomId) -> Unit,
    onNewRoom: () -> Unit,
    onFind: () -> Unit,
    modifier: Modifier = Modifier,
    /** Rooms with a live call: their rows show a call icon. */
    liveCallRooms: Set<RoomId> = emptySet(),
) {
    val colors = yapColors
    val compact = LocalWidthClass.current == WidthClass.Compact
    val other = viewText(view)
    val findInteraction = remember { MutableInteractionSource() }
    val findHovered by findInteraction.collectIsHoveredAsState()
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
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(if (findHovered) colors.modHover else colors.modSubtle)
                .hoverable(findInteraction)
                .clickable(role = Role.Button) { onFind() },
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
                if (requestCount > 0) {
                    item(key = "entry-requests") {
                        ViewEntry(stringResource(Res.string.roomlist_requests), requestCount, compact) {
                            onView(RoomPlacement.OTHERS)
                        }
                    }
                }
                if (blockedCount > 0) {
                    item(key = "entry-blocked") {
                        ViewEntry(stringResource(Res.string.roomlist_blocked), blockedCount, compact) {
                            onView(RoomPlacement.BLOCKED)
                        }
                    }
                }
            } else {
                item(key = "view-header") {
                    ViewHeader(
                        title = stringResource(other.title),
                        hint = stringResource(other.hint),
                        compact = compact,
                        onBack = { onView(RoomPlacement.MAIN) },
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
            } else if (items.isEmpty()) {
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
            } else {
                items(items, key = { roomKey(it.details.roomId) }) { item ->
                    RoomRow(
                        item = item,
                        liveCall = item.details.roomId in liveCallRooms,
                        selected = item.details.roomId == selectedId,
                        localId = localId,
                        availability = availability,
                        onClick = { onSelect(item.details.roomId) },
                        compact = compact,
                    )
                }
            }
        }
    }
}

/** An entry of the Main list that opens another view of the rooms, with how many rooms it holds. */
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
        Box(Modifier.clip(CircleShape).background(colors.modSubtle).padding(horizontal = 8.dp, vertical = 2.dp)) {
            BasicText(count.toString(), style = yapType.bodyXs.copy(color = colors.textStrong))
        }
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

/** One room of a list: avatar, title, latest message, unread dot, live call and mention badge; the sidebar and the inbox use it. */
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
    // TODO: [Self room] "close DM" will hide a DM from Main here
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
        if (isGroup || otherId == null) {
            val others = item.details.members
                .filter { it.status == RoomMemberStatus.ACTIVE && it.accountId != localId }
                .map { it.accountId }
            GroupAvatar(others, item.title, bg.compositeOver(colors.bgApp), avatar)
        } else {
            Box {
                YapAvatar(otherId, item.title, size = avatar)
                val online = availability[otherId]?.let { it == AvailabilityLabel.ONLINE }
                StatusDot(online, Modifier.align(Alignment.BottomEnd).size(12.dp))
            }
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
        if (liveCall) {
            Icon(
                FontAwesomeIcons.Solid.VolumeUp,
                stringResource(Res.string.call_live),
                Modifier.padding(horizontal = 4.dp).size(14.dp),
                colors.positive,
            )
        }
        MentionBadge(item.mentions, Modifier.padding(start = 4.dp))
    }
}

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
