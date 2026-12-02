package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Comments
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.thread_default_name
import yapyap.composeapp.generated.resources.thread_reply_many
import yapyap.composeapp.generated.resources.thread_reply_one

/** The chip under a message that started a thread: its name, reply count and latest activity; click opens the thread. */
@Composable
internal fun ThreadChip(
    thread: ThreadSummary,
    timestamps24h: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.sm)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val format = rememberTimestampFormatter(timestamps24h)
    val replies = if (thread.replyCount == 1) {
        stringResource(Res.string.thread_reply_one)
    } else {
        stringResource(Res.string.thread_reply_many, thread.replyCount)
    }
    Row(
        modifier.widthIn(max = 440.dp)
            .clip(shape)
            .background(if (hovered) colors.bgSurfaceHigh else colors.bgSurface)
            .border(1.dp, colors.borderNormal, shape)
            .hoverable(hover)
            .clickable(interactionSource = hover, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(FontAwesomeIcons.Solid.Comments, null, Modifier.size(14.dp), colors.textBrand)
        Spacer(Modifier.width(8.dp))
        BasicText(
            thread.name?.let(LocalReferenceNames.current::resolve) ?: stringResource(Res.string.thread_default_name),
            style = yapType.bodySmMedium.copy(color = colors.textLink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(10.dp))
        BasicText(replies, style = yapType.bodyXsMedium.copy(color = colors.textSubtle), maxLines = 1)
        Spacer(Modifier.width(8.dp))
        BasicText(
            format(thread.lastActivity.epochSeconds, 'R'),
            style = yapType.bodyXs.copy(color = colors.textMuted),
            maxLines = 1,
        )
    }
}
