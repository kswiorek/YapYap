package org.yapyap.gui.screens.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.prefs.MessageDisplay
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import kotlin.time.Instant

private val GUTTER = 56.dp
private val AVATAR = 40.dp

/** The space around the avatar inside its row's highlight: the same on the left, above and, for one line, below. */
private val AVATAR_INSET = (GUTTER - AVATAR) / 2

/**
 * Above and below the name and text of a message with an avatar. With one line of text, 47 dp with the space markdown
 * keeps around a block, the highlight comes out as tall as the avatar and an inset on both sides.
 */
private val HEADER_TOP = 5.dp
private val HEADER_BOTTOM = 4.dp

/** The most of a compact line the author's name takes, so the text beside it keeps its room on a phone. */
private val COMPACT_NAME_MAX = 120.dp

/** The space inside a message's highlight, above and below its content. */
internal fun messagePadding(showHeader: Boolean, display: MessageDisplay): PaddingValues = when {
    display == MessageDisplay.COZY && showHeader -> PaddingValues(top = HEADER_TOP, bottom = HEADER_BOTTOM)
    showHeader -> PaddingValues(top = 2.dp, bottom = 1.dp)
    else -> PaddingValues(vertical = 1.dp)
}

/**
 * Who wrote [item] and when, around its [body]. Cozy: an avatar in the gutter and a header line on the first message of
 * a group ([showHeader]), and the time in the gutter of an [active] follow-up. Compact: the time, the name and the body
 * side by side on every message, and no avatar.
 */
@Composable
internal fun MessageFrame(
    item: MessageDisplayItem,
    showHeader: Boolean,
    active: Boolean,
    context: MessageContext,
    callbacks: MessageCallbacks,
    body: @Composable () -> Unit,
) {
    val name = context.names[item.accountId] ?: stringResource(Res.string.room_unknown_user)
    Row(Modifier.fillMaxWidth()) {
        when (context.display) {
            MessageDisplay.COZY -> {
                Box(Modifier.width(GUTTER), contentAlignment = Alignment.TopCenter) {
                    DisableSelection {
                        if (showHeader) {
                            AuthorAvatar(item.accountId, name, context)
                        } else if (active) {
                            GutterTime(item.timestamp, context.timestamps24h)
                        }
                    }
                }
                Column(Modifier.weight(1f)) {
                    if (showHeader) {
                        DisableSelection { MessageHeader(item.accountId, item.timestamp, name, context, callbacks) }
                    }
                    body()
                }
            }

            MessageDisplay.COMPACT -> {
                DisableSelection {
                    Box(Modifier.width(GUTTER).padding(start = 4.dp)) {
                        YapTooltip(groupStampText(item.timestamp, context.timestamps24h)) {
                            GutterTime(item.timestamp, context.timestamps24h)
                        }
                    }
                    Box(Modifier.widthIn(max = COMPACT_NAME_MAX).padding(top = 2.dp, end = 8.dp)) {
                        AuthorName(item.accountId, name, context, callbacks)
                    }
                }
                Column(Modifier.weight(1f)) { body() }
            }
        }
    }
}

@Composable
private fun AuthorAvatar(accountId: AccountId, name: String, context: MessageContext) {
    val online = context.availability[accountId]?.let { it == AvailabilityLabel.ONLINE }
    AccountMenuArea(accountId) {
        Box(Modifier.padding(top = AVATAR_INSET - HEADER_TOP)) {
            YapAvatar(accountId, name, size = AVATAR)
            StatusDot(online, Modifier.align(Alignment.BottomEnd).size(12.dp))
        }
    }
}

/** Name and group stamp share a flow row: the stamp drops underneath instead of crushing the name on narrow windows. */
@Composable
private fun MessageHeader(
    accountId: AccountId,
    timestamp: Instant,
    name: String,
    context: MessageContext,
    callbacks: MessageCallbacks,
) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        AuthorName(accountId, name, context, callbacks)
        BasicText(
            groupStampText(timestamp, context.timestamps24h),
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
            maxLines = 1,
        )
    }
}

/** The author's name in their role's colour; a click opens their profile, a right-click their menu. */
@Composable
private fun AuthorName(accountId: AccountId, name: String, context: MessageContext, callbacks: MessageCallbacks) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    AccountMenuArea(accountId) {
        BasicText(
            name,
            style = yapType.bodyMdMedium.copy(
                color = when {
                    context.names[accountId] == null -> colors.textMuted
                    else -> context.nameColours[accountId] ?: colors.textStrong
                },
                textDecoration = if (hovered) TextDecoration.Underline else null,
            ),
            modifier = Modifier.clickable(interactionSource = interaction, indication = null) {
                callbacks.onAuthorClick(accountId)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The short time in the gutter beside a message. */
@Composable
private fun GutterTime(timestamp: Instant, use24h: Boolean) {
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val time = remember(timestamp, use24h, am, pm) { formatTime(timestamp, use24h, am, pm) }
    BasicText(
        time,
        style = yapType.bodyXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 4.dp),
        maxLines = 1,
    )
}
