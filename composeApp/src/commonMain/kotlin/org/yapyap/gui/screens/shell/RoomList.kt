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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.VolumeUp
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
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_live
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.desc_new_room
import yapyap.composeapp.generated.resources.roomlist_dm
import yapyap.composeapp.generated.resources.roomlist_empty_action
import yapyap.composeapp.generated.resources.roomlist_empty_title
import yapyap.composeapp.generated.resources.roomlist_gap_preview
import yapyap.composeapp.generated.resources.roomlist_member_count
import yapyap.composeapp.generated.resources.roomlist_mention_badge
import yapyap.composeapp.generated.resources.roomlist_search_hint
import yapyap.composeapp.generated.resources.roomlist_sent_file
import yapyap.composeapp.generated.resources.roomlist_unsupported

private const val PREVIEW_MAX_CHARS = 80
private const val SEARCH_FIELD_BG_ALPHA = 0.4f

/** A room row on a Compact window (a phone): a touch-sized row with a larger avatar and text. */
private val COMPACT_ROW_HEIGHT = 64.dp
private val COMPACT_AVATAR = 40.dp
private val AVATAR = 32.dp

/**
 * The Home room list pane: search entry, then the standalone rooms under a header with a new-room button; touch-sized
 * on Compact.
 */
@Composable
fun RoomList(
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
    // Fills the pane: fixed search and section header, weight(1f) list.
    Column(
        modifier.fillMaxSize().background(colors.bgApp).padding(horizontal = 8.dp),
    ) {
        // Opens the quick switcher.
        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 8.dp)
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(colors.bgApp.copy(alpha = SEARCH_FIELD_BG_ALPHA))
                .clickable { onFind() }
                .padding(horizontal = 12.dp, vertical = if (compact) 14.dp else 9.dp),
        ) {
            BasicText(
                stringResource(Res.string.roomlist_search_hint),
                style = yapType.bodySm.copy(color = colors.textMuted),
            )
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            item(key = "dm-header") {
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
            if (items.isEmpty()) {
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

@Composable
private fun RoomRow(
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
    val isGroup = item.details.isGroup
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
        val otherId = item.details.members.firstOrNull { it.accountId != localId }?.accountId
            ?: item.details.members.firstOrNull()?.accountId
        if (isGroup || otherId == null) {
            GroupAvatar(item.title, avatar)
        } else {
            Box {
                YapAvatar(otherId, item.title, size = avatar)
                val online = availability[otherId]?.let { it == AvailabilityLabel.ONLINE }
                StatusDot(online, Modifier.align(Alignment.BottomEnd).size(12.dp))
            }
        }
        Spacer(Modifier.width(if (compact) 12.dp else 8.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                item.title,
                style = (if (compact) yapType.bodyMdMedium else yapType.bodySmMedium).copy(
                    color = when {
                        item.muted -> colors.textMuted
                        item.unread || selected -> colors.textStrong
                        else -> colors.textSubtle
                    },
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
        if (item.mentionDot) {
            Box(
                Modifier.clip(CircleShape).background(colors.danger).padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                BasicText(
                    stringResource(Res.string.roomlist_mention_badge),
                    style = yapType.bodyXs.copy(color = colors.textStrong)
                )
            }
        }
    }
}

@Composable
private fun GroupAvatar(name: String, size: Dp) {
    val first = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "#"
    Box(
        Modifier.size(size).clip(CircleShape).background(yapColors.bgAccent),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(first, style = yapType.bodySmMedium.copy(color = yapColors.textStrong))
    }
}
