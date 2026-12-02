package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.embeds.MessageEmbeds
import org.yapyap.gui.files.AttachmentView
import org.yapyap.gui.theme.YapColors
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_gap_not_loaded
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.mention_unknown_name


/** One message item: its rendered text, embeds and attachments, or the divider for a gap in history. */
@Composable
fun MessageBody(
    item: MessageDisplayItem,
    names: Map<AccountId, String>,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    roomNames: Map<RoomId, String> = emptyMap(),
) {
    when (item) {
        is MessageDisplayItem.Text -> Column(modifier) {
            if (item.text.isNotEmpty()) MessageMarkdown(item.text, names, roomNames, onRoomRef)
            MessageEmbeds(item.messageId, item.text, Modifier.padding(top = 4.dp))
            item.attachments.forEach { AttachmentView(it, onError, Modifier.padding(top = 4.dp)) }
        }

        is MessageDisplayItem.Unreadable -> BasicText(
            stringResource(Res.string.chat_unreadable_message),
            style = yapType.bodyMd.copy(color = yapColors.textMuted, fontStyle = FontStyle.Italic),
            modifier = modifier,
        )

        is MessageDisplayItem.Gap -> GapDivider(modifier)
    }
}

@Composable
fun GapDivider(modifier: Modifier = Modifier) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).background(colors.borderNormal).padding(vertical = 0.5.dp))
        BasicText(
            stringResource(Res.string.chat_gap_not_loaded),
            style = yapType.bodyXs.copy(color = colors.textMuted),
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Box(Modifier.weight(1f).background(colors.borderNormal).padding(vertical = 0.5.dp))
    }
}
