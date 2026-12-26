package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.annotator.DefaultAnnotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.model.DefaultMarkdownColors
import com.mikepenz.markdown.model.DefaultMarkdownTypography
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownAnnotatorConfig
import com.mikepenz.markdown.model.markdownPadding
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Copy
import compose.icons.fontawesomeicons.solid.ExternalLinkAlt
import compose.icons.fontawesomeicons.solid.Link
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.onSecondaryPress
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.markdown.DiscordSpanStyles
import org.yapyap.gui.markdown.SpoilerRun
import org.yapyap.gui.markdown.TokenRun
import org.yapyap.gui.markdown.withDiscordSpans
import org.yapyap.gui.markdown.withSearchHighlight
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.theme.YapColors
import org.yapyap.gui.theme.YapType
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.code_copy
import yapyap.composeapp.generated.resources.link_copy
import yapyap.composeapp.generated.resources.link_open
import yapyap.composeapp.generated.resources.mention_unknown_name
import yapyap.composeapp.generated.resources.mention_unknown_room
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/** Link schemes a message may open; any other link stays text that can still be copied. */
private val OPENABLE_SCHEMES = setOf("http", "https", "mailto")

/** True when a click on [url] may open it: only web and mail links, never `file:` or `javascript:`. */
fun isOpenableUrl(url: String): Boolean = url.substringBefore(':', "").lowercase() in OPENABLE_SCHEMES

/** The Discord spans for the message being drawn, so every text block of it shares them. */
private val LocalDiscordSpans = staticCompositionLocalOf<DiscordSpanStyles> { error("No Discord spans provided") }

/** The search words marked in every text block of the message being drawn, null outside a search. */
private val LocalSearchHighlight = staticCompositionLocalOf<SearchTerms?> { null }

/**
 * A message's text as Discord would draw it: [DiscordMarkdownTransformer] adapts it to the
 * markdown library, which parses and lays out the blocks; every text block then gets the
 * Discord-only spans ([withDiscordSpans]) and right-click on a link opens Open / Copy.
 * [names] and [roomNames] resolve mention and room tokens; [onRoomRef] opens a referenced room;
 * [highlight] marks where a search matched in the drawn text.
 */
@Composable
fun MessageMarkdown(
    raw: String,
    names: Map<AccountId, String>,
    roomNames: Map<RoomId, String>,
    onRoomRef: (RoomId) -> Unit,
    modifier: Modifier = Modifier,
    highlight: SearchTerms? = null,
) {
    val colors = yapColors
    val prefs by LocalUiPreferences.current.prefs.collectAsState()
    val transformed = remember(raw) { DiscordMarkdownTransformer.transform(raw) }
    var revealed by remember(raw) { mutableStateOf(emptySet<Int>()) }
    val currentOnRoomRef by rememberUpdatedState(onRoomRef)
    val unknownName = stringResource(Res.string.mention_unknown_name)
    val unknownRoom = stringResource(Res.string.mention_unknown_room)
    val timestamps = rememberTimestampFormatter(prefs.chat.timestamps24h)
    val spans = remember(names, roomNames, revealed, colors, unknownName, unknownRoom, timestamps) {
        discordSpanStyles(
            colors, names, roomNames, unknownName, unknownRoom, timestamps, revealed,
            onRoomRef = { currentOnRoomRef(it) },
            onReveal = { revealed = revealed + it },
        )
    }
    val type = yapType
    val typography = remember(colors, type) { messageTypography(colors, type) }
    CompositionLocalProvider(LocalDiscordSpans provides spans, LocalSearchHighlight provides highlight) {
        Markdown(
            content = transformed,
            colors = DefaultMarkdownColors(
                text = colors.textDefault,
                codeBackground = colors.codeBg,
                inlineCodeBackground = colors.codeBg,
                dividerColor = colors.borderNormal,
                tableBackground = colors.bgSurface,
            ),
            typography = typography,
            modifier = modifier,
            padding = markdownPadding(block = 1.dp, list = 2.dp, listItemTop = 1.dp, listItemBottom = 1.dp),
            annotator = markdownAnnotator(config = markdownAnnotatorConfig(eolAsNewLine = true)),
            components = messageComponents,
            // Parse in composition: a message is short, and an async parse would draw it empty first.
            immediate = true,
        )
    }
}

private val messageComponents = markdownComponents(
    text = { DiscordText(it, it.typography.text) },
    paragraph = { DiscordText(it, it.typography.paragraph) },
    heading1 = { DiscordText(it, it.typography.h1, MarkdownTokenTypes.ATX_CONTENT) },
    heading2 = { DiscordText(it, it.typography.h2, MarkdownTokenTypes.ATX_CONTENT) },
    heading3 = { DiscordText(it, it.typography.h3, MarkdownTokenTypes.ATX_CONTENT) },
    heading4 = { DiscordText(it, it.typography.h4, MarkdownTokenTypes.ATX_CONTENT) },
    heading5 = { DiscordText(it, it.typography.h5, MarkdownTokenTypes.ATX_CONTENT) },
    heading6 = { DiscordText(it, it.typography.h6, MarkdownTokenTypes.ATX_CONTENT) },
    // The dialect layer escapes these; should one get through, it shows as typed.
    setextHeading1 = { SourceText(it) },
    setextHeading2 = { SourceText(it) },
    horizontalRule = { SourceText(it) },
    table = { SourceText(it) },
    image = { SourceText(it) },
    codeFence = { CodeFence(it) },
)

/** One block's inline content, built by the library and finished with the Discord spans. */
@Composable
private fun DiscordText(model: MarkdownComponentModel, style: TextStyle, contentType: IElementType? = null) {
    val colors = yapColors
    val spans = LocalDiscordSpans.current
    val highlight = LocalSearchHighlight.current
    val node = contentType?.let { model.node.findChildOfType(it) } ?: model.node
    val settings = remember(colors) {
        DefaultAnnotatorSettings(
            linkTextSpanStyle = linkStyles(colors),
            codeSpanStyle = SpanStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 0.85.em(style),
                background = colors.codeBg
            ),
            annotator = markdownAnnotator(config = markdownAnnotatorConfig(eolAsNewLine = true)),
            linkInteractionListener = LinkInteractionListener { link ->
                (link as? LinkAnnotation.Url)?.url?.takeIf(::isOpenableUrl)?.let(::openUrl)
            },
        )
    }
    val text = remember(model.content, node, style, spans, settings, highlight, colors) {
        buildAnnotatedString {
            pushStyle(style.toSpanStyle())
            buildMarkdownAnnotatedString(model.content, node, settings)
            pop()
        }.withDiscordSpans(spans).let { if (highlight == null) it else it.withSearchHighlight(highlight, colors) }
    }
    RichText(text, style)
}

private fun Double.em(style: TextStyle) = (style.fontSize.value * this).sp

/** A block the dialect layer should have escaped, drawn as its source text. */
@Composable
private fun SourceText(model: MarkdownComponentModel) {
    RichText(AnnotatedString(model.node.getTextInNode(model.content).toString()), model.typography.paragraph)
}

/**
 * Text whose links open on click and offer Open / Copy on right-click. In a message row it also records the link a
 * touch press lands on ([LocalPressedTarget]), which the row's long-press sheet then leads with.
 */
@Composable
private fun RichText(text: AnnotatedString, style: TextStyle) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var menu by remember { mutableStateOf<Pair<IntOffset, String>?>(null) }
    val pressed = LocalPressedTarget.current
    Box {
        BasicText(
            text,
            style = style,
            onTextLayout = { layout = it },
            modifier = Modifier.onSecondaryPress { position ->
                val url = layout?.let { linkAt(text, it, position.x, position.y) } ?: return@onSecondaryPress false
                menu = IntOffset(position.x.roundToInt(), position.y.roundToInt()) to url
                true
            }.then(
                if (pressed == null) {
                    Modifier
                } else {
                    Modifier.pointerInput(text, pressed) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            layout?.let { pressed.url = linkAt(text, it, down.position.x, down.position.y) }
                        }
                    }
                },
            ),
        )
        menu?.let { (offset, url) ->
            YapContextMenu(offset = offset, items = linkMenuItems(url), onDismiss = { menu = null })
        }
    }
}

/** What a link offers in a menu or a message's action sheet: open it (when it can be opened here) and copy it. */
@Composable
internal fun linkMenuItems(url: String): List<ContextMenuItem> = listOfNotNull(
    if (isOpenableUrl(url)) {
        ContextMenuItem(FontAwesomeIcons.Solid.ExternalLinkAlt, stringResource(Res.string.link_open)) { openUrl(url) }
    } else {
        null
    },
    ContextMenuItem(FontAwesomeIcons.Solid.Link, stringResource(Res.string.link_copy)) { copyToClipboard(url) },
)

/** The URL of the link drawn under ([x], [y]), or null when the point is not on a link. */
private fun linkAt(text: AnnotatedString, layout: TextLayoutResult, x: Float, y: Float): String? {
    if (text.isEmpty()) return null
    val line = layout.getLineForVerticalPosition(y)
    if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null
    val offset = layout.getOffsetForPosition(androidx.compose.ui.geometry.Offset(x, y)).coerceIn(0, text.length - 1)
    return text.getLinkAnnotations(offset, offset + 1).firstNotNullOfOrNull { (it.item as? LinkAnnotation.Url)?.url }
}

/** A fence's code, read line by line: in a quote the source between two lines holds the quote's marks. */
@Composable
private fun CodeFence(model: MarkdownComponentModel) {
    val parts = model.node.children.dropWhile { it.type != MarkdownTokenTypes.EOL }.drop(1)
    val code = parts.joinToString("") {
        when (it.type) {
            MarkdownTokenTypes.CODE_FENCE_CONTENT -> it.getTextInNode(model.content)
            MarkdownTokenTypes.EOL -> "\n"
            else -> ""
        }
    }.removeSuffix("\n")
    val info = model.node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(model.content)?.toString()
    val (language, spoiler) = DiscordMarkdownTransformer.fenceInfo(info)
    CodeBlock(code, language, spoiler?.let(LocalDiscordSpans.current.spoiler))
}

/**
 * A code block: monospace on the code background, its lines wrapped, with its language and a copy button. In a hidden
 * [spoiler] it is one covered area that a click reveals.
 */
@Composable
private fun CodeBlock(code: String, language: String?, spoiler: SpoilerRun?) {
    val colors = yapColors
    val shape = RoundedCornerShape(6.dp)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val hidden = spoiler?.reveal as? LinkAnnotation.Clickable
    val touch = touchInput()
    Box(
        Modifier.fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(shape)
            .background(if (hidden == null) colors.codeBg else colors.spoilerBg)
            .border(1.dp, colors.codeBorder, shape)
            .hoverable(hover)
            .then(
                if (hidden == null) {
                    Modifier
                } else {
                    Modifier.clickable { hidden.linkInteractionListener?.onClick(hidden) }
                },
            ),
    ) {
        // Touch has no hover to reveal the copy button: it always shows there, beside the code.
        Column(Modifier.padding(start = 12.dp, end = if (touch) 40.dp else 12.dp, top = 8.dp, bottom = 8.dp)) {
            val ink = if (hidden == null) colors.textDefault else Color.Transparent
            if (!language.isNullOrBlank()) {
                DisableSelection {
                    BasicText(
                        language,
                        style = yapType.bodyXs.copy(color = if (hidden == null) colors.textMuted else ink),
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }
            val text = @Composable {
                BasicText(code, style = yapType.bodySm.copy(color = ink, fontFamily = FontFamily.Monospace))
            }
            if (hidden == null) text() else DisableSelection { text() }
        }
        if (hidden == null && (hovered || touch)) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(4.dp)
                    .clip(RoundedCornerShape(4.dp)).background(colors.bgSurfaceHigh),
            ) {
                YapIconButton(
                    FontAwesomeIcons.Regular.Copy,
                    stringResource(Res.string.code_copy),
                    onClick = { copyToClipboard(code) },
                    size = 14.dp,
                    tint = colors.iconHover,
                )
            }
        }
    }
}

private fun linkStyles(colors: YapColors) = TextLinkStyles(
    style = SpanStyle(color = colors.textLink),
    hoveredStyle = SpanStyle(color = colors.textLink, textDecoration = TextDecoration.Underline),
)

private fun messageTypography(colors: YapColors, type: YapType): DefaultMarkdownTypography {
    val body = type.bodyMd.copy(color = colors.textDefault)
    val strong = colors.textStrong
    return DefaultMarkdownTypography(
        h1 = type.headingXl.copy(color = strong),
        h2 = type.headingLg.copy(color = strong),
        h3 = type.headingMd.copy(color = strong),
        h4 = body,
        h5 = body,
        // `-#` subtext.
        h6 = type.bodyXs.copy(color = colors.textMuted),
        text = body,
        code = type.bodySm.copy(color = colors.textDefault, fontFamily = FontFamily.Monospace),
        inlineCode = body.copy(fontFamily = FontFamily.Monospace),
        // Only the bar beside a quote takes this colour; its text is a paragraph.
        quote = body.copy(color = colors.borderStrong),
        paragraph = body,
        ordered = body,
        bullet = body,
        list = body,
        textLink = linkStyles(colors),
        table = body,
    )
}

/** The spans for one message: mention and room pills, timestamps, underline and spoilers. */
private fun discordSpanStyles(
    colors: YapColors,
    names: Map<AccountId, String>,
    roomNames: Map<RoomId, String>,
    unknownName: String,
    unknownRoom: String,
    timestamps: (seconds: Long, style: Char) -> String,
    revealed: Set<Int>,
    onRoomRef: (RoomId) -> Unit,
    onReveal: (Int) -> Unit,
): DiscordSpanStyles {
    val pill = SpanStyle(color = colors.mentionFg, background = colors.mentionBg, fontWeight = FontWeight.Medium)
    return DiscordSpanStyles(
        underline = SpanStyle(textDecoration = TextDecoration.Underline),
        spoiler = { number ->
            if (number in revealed) {
                SpoilerRun(SpanStyle(background = colors.bgSurfaceHigh), reveal = null)
            } else {
                SpoilerRun(
                    SpanStyle(color = Color.Transparent, background = colors.spoilerBg),
                    LinkAnnotation.Clickable("spoiler") { onReveal(number) },
                )
            }
        },
        token = { payload ->
            when {
                payload == DiscordMarkdownTransformer.TOKEN_EVERYONE -> TokenRun("@everyone", pill)
                payload.startsWith(DiscordMarkdownTransformer.TOKEN_USER) -> {
                    val id =
                        runCatching { AccountId(payload.removePrefix(DiscordMarkdownTransformer.TOKEN_USER)) }.getOrNull()
                    TokenRun("@${id?.let { names[it] } ?: unknownName}", pill)
                }

                payload.startsWith(DiscordMarkdownTransformer.TOKEN_ROOM) -> {
                    val room =
                        runCatching { RoomId(Uuid.parse(payload.removePrefix(DiscordMarkdownTransformer.TOKEN_ROOM))) }
                            .getOrNull()
                    TokenRun(
                        "#${room?.let { roomNames[it] } ?: unknownRoom}",
                        pill,
                        room?.let { LinkAnnotation.Clickable("room") { _ -> onRoomRef(it) } },
                    )
                }

                payload.startsWith(DiscordMarkdownTransformer.TOKEN_TIME) -> {
                    val parts = payload.removePrefix(DiscordMarkdownTransformer.TOKEN_TIME).split(':')
                    val seconds = parts.getOrNull(0)?.toLongOrNull()
                    val style = parts.getOrNull(1)?.firstOrNull() ?: 'f'
                    seconds?.let { TokenRun(timestamps(it, style), SpanStyle(background = colors.bgSurfaceHigh)) }
                }

                else -> null
            }
        },
    )
}
