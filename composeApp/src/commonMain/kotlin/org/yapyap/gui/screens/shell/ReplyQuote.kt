package org.yapyap.gui.screens.shell

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.reply_attachment_only
import yapyap.composeapp.generated.resources.reply_original_missing
import yapyap.composeapp.generated.resources.room_unknown_user

/** What a reply shows of the message it quotes. */
sealed interface Quote {
    /** Still being fetched. */
    data object Loading : Quote

    /** Unknown here or hidden. */
    data object Missing : Quote

    /** [loadedInChat] is true when the message is in the chat window, so the preview can scroll to it. */
    data class Found(val item: MessageDisplayItem.Text, val loadedInChat: Boolean) : Quote
}

/** The quote of [id]: the chat window's own copy first, then what the controller [fetched]. */
fun resolveQuote(
    id: MessageId,
    loaded: Map<MessageId, MessageDisplayItem>,
    fetched: Map<MessageId, MessageDisplayItem.Text?>,
): Quote {
    (loaded[id] as? MessageDisplayItem.Text)?.let { return Quote.Found(it, loadedInChat = true) }
    if (id !in fetched) return Quote.Loading
    return fetched[id]?.let { Quote.Found(it, loadedInChat = false) } ?: Quote.Missing
}

private val ConnectorWidth = 56.dp

/** The line above a reply: a curved connector down to the avatar, then the quoted author and a one-line excerpt. */
@Composable
internal fun ReplyPreview(
    quote: Quote,
    names: Map<AccountId, String>,
    onJump: (MessageId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Row(modifier.fillMaxWidth().height(22.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(ConnectorWidth).fillMaxHeight()) {
            val x = 28.dp.toPx()
            val y = size.height / 2
            val radius = 7.dp.toPx()
            val path = Path().apply {
                moveTo(x, size.height)
                lineTo(x, y + radius)
                quadraticTo(x, y, x + radius, y)
                lineTo(size.width - 6.dp.toPx(), y)
            }
            drawPath(path, colors.borderStrong, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        }
        when (quote) {
            Quote.Loading -> Spacer(Modifier.width(1.dp))
            Quote.Missing -> BasicText(
                stringResource(Res.string.reply_original_missing),
                style = yapType.bodyXs.copy(color = colors.textMuted, fontStyle = FontStyle.Italic),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            is Quote.Found -> {
                val author = names[quote.item.accountId] ?: stringResource(Res.string.room_unknown_user)
                val excerpt = quoteExcerpt(quote.item.text).ifEmpty { stringResource(Res.string.reply_attachment_only) }
                Row(
                    Modifier.weight(1f).clickable(enabled = quote.loadedInChat) { onJump(quote.item.messageId) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(quote.item.accountId, author, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    BasicText(
                        author,
                        style = yapType.bodyXsMedium.copy(color = colors.textSubtle),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(6.dp))
                    BasicText(
                        excerpt,
                        style = yapType.bodyXs.copy(color = colors.textMuted),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        }
    }
}
