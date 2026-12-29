package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.embeds.EmbedExtractor
import org.yapyap.gui.embeds.MessageEmbeds
import org.yapyap.gui.files.AttachmentView
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_gap_not_loaded
import yapyap.composeapp.generated.resources.chat_unreadable_message


/**
 * One message item: its rendered text, embeds and attachments, or the divider for a gap in history.
 * [highlight] marks where a search matched in the text and in the file names.
 */
@Composable
fun MessageBody(
    item: MessageDisplayItem,
    names: Map<AccountId, String>,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    roomNames: Map<RoomId, String> = emptyMap(),
    highlight: SearchTerms? = null,
) {
    when (item) {
        is MessageDisplayItem.Text -> Column(modifier) {
            if (item.text.isNotEmpty()) MessageMarkdown(item.text, names, roomNames, onRoomRef, highlight = highlight)
            MediaGate(
                item.messageId,
                hasMedia = {
                    item.attachments.isNotEmpty() || remember(item.text) { EmbedExtractor.extract(item.text).isNotEmpty() }
                },
            ) {
                MessageEmbeds(item.messageId, item.text, Modifier.padding(top = 4.dp))
                val pressed = LocalPressedTarget.current
                item.attachments.forEach { attachment ->
                    // In a message row a press records the attachment, which the row's menu then leads with.
                    val recordPress = pressed?.let { target ->
                        Modifier.pointerInput(attachment, target) {
                            awaitPointerEventScope {
                                while (true) {
                                    if (awaitPointerEvent().type == PointerEventType.Press) target.attachment = attachment
                                }
                            }
                        }
                    } ?: Modifier
                    AttachmentView(attachment, onError, Modifier.padding(top = 4.dp).then(recordPress), highlight)
                }
            }
        }

        is MessageDisplayItem.Unreadable -> BasicText(
            stringResource(Res.string.chat_unreadable_message),
            style = yapType.bodyMd.copy(color = yapColors.textMuted, fontStyle = FontStyle.Italic),
            modifier = modifier,
        )

        is MessageDisplayItem.Gap -> GapDivider(modifier)

        // Call log lines are drawn with the call GUI (AV plan step 3.5).
        is MessageDisplayItem.Call -> Unit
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
