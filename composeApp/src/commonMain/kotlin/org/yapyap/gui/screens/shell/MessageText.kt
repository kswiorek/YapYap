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
import org.yapyap.gui.markdown.Block
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.markdown.Inline
import org.yapyap.gui.markdown.InlineStyle
import org.yapyap.gui.markdown.parseInline
import org.yapyap.gui.markdown.splitBlocks
import org.yapyap.gui.theme.YapColors
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_gap_not_loaded
import yapyap.composeapp.generated.resources.mention_unknown_name

private const val URL_TAG = "url"
private const val ROOM_TAG = "room"
private const val SPOILER_TAG = "spoiler"
private const val SPOILER_MASK = '▓'
private const val SPOILER_MASK_MAX = 32
private const val BULLET = "• "

/** One message item: its rendered text, embeds and attachments, or the divider for a gap in history. */
@Composable
fun MessageBody(
    item: MessageDisplayItem,
    names: Map<AccountId, String>,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (item) {
        is MessageDisplayItem.Text -> Column(modifier) {
            if (item.text.isNotEmpty()) TextBody(item.text, names, onRoomRef)
            MessageEmbeds(item.messageId, item.text, Modifier.padding(top = 4.dp))
            item.attachments.forEach { AttachmentView(it, onError, Modifier.padding(top = 4.dp)) }
        }

        is MessageDisplayItem.Gap -> GapDivider(modifier)
    }
}

@Composable
private fun TextBody(
    raw: String,
    names: Map<AccountId, String>,
    onRoomRef: (RoomId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val blocks = remember(raw) { splitBlocks(DiscordMarkdownTransformer.transform(raw)) }
    var spoilerRevealed by remember(raw) { mutableStateOf(false) }
    Column(modifier) {
        blocks.forEach { block ->
            when (block) {
                is Block.Code -> Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.codeBg)
                        .padding(10.dp),
                ) {
                    BasicText(
                        block.text,
                        style = yapType.bodyMd.copy(
                            color = colors.textDefault,
                            fontFamily = FontFamily.Monospace,
                        ),
                    )
                }

                is Block.Header -> BasicText(
                    block.text,
                    style = when (block.level) {
                        1 -> yapType.headingXl
                        2 -> yapType.headingLg
                        else -> yapType.bodyMdMedium
                    }.copy(color = colors.textStrong),
                    modifier = Modifier.padding(vertical = 2.dp),
                )

                is Block.Quote -> Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .height(IntrinsicSize.Min),
                ) {
                    Box(
                        Modifier
                            .padding(end = 8.dp)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(colors.borderStrong),
                    )
                    InlineText(block.text, names, onRoomRef, spoilerRevealed) { spoilerRevealed = true }
                }

                is Block.ListItem -> Row(Modifier.fillMaxWidth()) {
                    BasicText(
                        if (block.ordered) "${block.number}. " else BULLET,
                        style = yapType.bodyMd.copy(color = colors.textDefault),
                    )
                    InlineText(block.text, names, onRoomRef, spoilerRevealed) { spoilerRevealed = true }
                }

                is Block.Para -> InlineText(block.text, names, onRoomRef, spoilerRevealed) { spoilerRevealed = true }
            }
        }
    }
}

@Composable
private fun InlineText(
    text: String,
    names: Map<AccountId, String>,
    onRoomRef: (RoomId) -> Unit,
    spoilerRevealed: Boolean,
    onRevealSpoiler: () -> Unit,
) {
    val colors = yapColors
    val unknownName = stringResource(Res.string.mention_unknown_name)
    val runs = remember(text) { parseInline(text) }
    val currentOnRoomRef by rememberUpdatedState(onRoomRef)
    val currentOnRevealSpoiler by rememberUpdatedState(onRevealSpoiler)
    val annotated = remember(runs, names, spoilerRevealed, colors, unknownName) {
        buildInline(
            runs, names, unknownName, spoilerRevealed, colors,
            onRoomRef = { currentOnRoomRef(it) },
            onRevealSpoiler = { currentOnRevealSpoiler() },
        )
    }
    BasicText(annotated, style = yapType.bodyMd.copy(color = colors.textDefault))
}

private fun buildInline(
    runs: List<Inline>,
    names: Map<AccountId, String>,
    unknownName: String,
    spoilerRevealed: Boolean,
    colors: YapColors,
    onRoomRef: (RoomId) -> Unit,
    onRevealSpoiler: () -> Unit,
): AnnotatedString {
    val linkStyles = TextLinkStyles(
        style = SpanStyle(color = colors.textLink),
        hoveredStyle = SpanStyle(textDecoration = TextDecoration.Underline),
    )
    val mention = SpanStyle(color = colors.mentionFg, background = colors.mentionBg)
    return buildAnnotatedString {
        for (run in runs) {
            when (run) {
                is Inline.Plain -> append(run.text)
                is Inline.Styled -> withStyle(styleOf(run.style, colors)) { append(run.text) }
                is Inline.Spoiler ->
                    if (spoilerRevealed) {
                        append(run.text)
                    } else {
                        val hidden = TextLinkStyles(SpanStyle(color = Color.Transparent, background = colors.spoilerBg))
                        withLink(LinkAnnotation.Clickable(SPOILER_TAG, hidden) { onRevealSpoiler() }) {
                            append(SPOILER_MASK.toString().repeat(run.text.length.coerceAtMost(SPOILER_MASK_MAX)))
                        }
                    }

                is Inline.Link ->
                    withLink(LinkAnnotation.Clickable(URL_TAG, linkStyles) { openUrl(run.url) }) { append(run.label) }

                is Inline.Mention -> withStyle(mention) { append("@${names[run.accountId] ?: unknownName}") }
                Inline.Everyone -> withStyle(mention) { append("@everyone") }
                is Inline.RoomRef ->
                    withLink(LinkAnnotation.Clickable(ROOM_TAG, linkStyles) { onRoomRef(run.roomId) }) {
                        append("#${run.roomId.value}")
                    }
            }
        }
    }
}

private fun styleOf(style: InlineStyle, colors: YapColors): SpanStyle = when (style) {
    InlineStyle.CODE -> SpanStyle(fontFamily = FontFamily.Monospace, background = colors.codeBg)
    InlineStyle.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
    InlineStyle.BOLD_ITALIC -> SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)
    InlineStyle.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
    InlineStyle.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    InlineStyle.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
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
