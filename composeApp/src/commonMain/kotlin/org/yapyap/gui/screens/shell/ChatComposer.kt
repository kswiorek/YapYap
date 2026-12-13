package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Smile
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.isConfirmKeyPress
import org.yapyap.gui.composer.ComposerEdit
import org.yapyap.gui.composer.ComposerSuggestion
import org.yapyap.gui.composer.EmojiPickerPopup
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.composer.SuggestionPopup
import org.yapyap.gui.composer.activeQuery
import org.yapyap.gui.composer.applySuggestion
import org.yapyap.gui.composer.insertText
import org.yapyap.gui.composer.suggestionsFor
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.mentions.ReferenceTransformation
import org.yapyap.gui.mentions.keepReferencesWhole
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_composer_hint
import yapyap.composeapp.generated.resources.desc_attach
import yapyap.composeapp.generated.resources.desc_emoji_picker
import yapyap.composeapp.generated.resources.reply_cancel
import yapyap.composeapp.generated.resources.reply_replying_to

/** How far past [ChatComposer]'s `maxBytes` the field still takes input, so an over-long paste shows its count in red. */
private const val OVERFLOW_SLACK_BYTES = 512

/** One line of the composer: the buttons fill this height so their icons centre on the first line. */
private val LineHeight = 24.dp

/** The composer's icon glyphs: the attach and emoji buttons, and the reply bar's dismiss. */
private val IconSize = 18.dp
private val ReplyIconSize = 12.dp

/**
 * The message input with its attach and emoji buttons and byte counter. [onSend] fires on Enter (or
 * Ctrl/Cmd+Enter when [sendWithEnter] is off); Shift+Enter inserts a newline.
 *
 * Typing `@`, `#` or `:xx` at a word start opens an autocomplete popup over [members], [rooms] or the
 * emoji table; while it is open Up/Down/Enter/Tab/Esc drive it and Enter never sends.
 */
@Composable
fun ChatComposer(
    value: String,
    onValueChange: (String) -> Unit,
    title: String,
    maxBytes: Int,
    showCharCount: Boolean,
    sendWithEnter: Boolean,
    onSend: () -> Unit,
    onAttach: () -> Unit,
    modifier: Modifier = Modifier,
    members: List<MentionCandidate> = emptyList(),
    rooms: List<RoomCandidate> = emptyList(),
    /** The message being replied to: a bar shows above the input, and Esc in the input calls [onCancelReply]. */
    reply: ReplyTarget? = null,
    onCancelReply: () -> Unit = {},
) {
    val colors = yapColors
    var field by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    // The parent owns the text (draft restore, clear after send); the cursor is only known here.
    if (field.text != value) field = TextFieldValue(value, TextRange(value.length))

    var selected by remember { mutableIntStateOf(0) }
    var dismissedAt by remember { mutableStateOf<Int?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    LaunchedEffect(reply?.messageId) { if (reply != null) focus.requestFocus() }

    val active = if (field.selection.collapsed) activeQuery(field.text, field.selection.start) else null
    LaunchedEffect(active?.query, active?.kind) { selected = 0 }
    LaunchedEffect(active == null) { if (active == null) dismissedAt = null }
    val suggestions = remember(active, members, rooms) {
        if (active == null || active.start == dismissedAt) emptyList() else suggestionsFor(active, members, rooms)
    }
    val current = selected.coerceIn(0, maxOf(0, suggestions.lastIndex))

    fun fits(text: String) = text.encodeToByteArray().size <= maxBytes + OVERFLOW_SLACK_BYTES

    // The text keeps the ids of its references; the field shows their names and edits each as one unit.
    val referenceNames = LocalReferenceNames.current
    val referenceStyle = SpanStyle(color = colors.mentionFg, background = colors.mentionBg)
    val references =
        remember(referenceNames, referenceStyle) { ReferenceTransformation(referenceNames, referenceStyle) }

    fun apply(edit: ComposerEdit) {
        if (!fits(edit.text)) return
        field = TextFieldValue(edit.text, TextRange(edit.cursor))
        onValueChange(edit.text)
    }

    fun pick(suggestion: ComposerSuggestion) {
        val query = active ?: return
        apply(applySuggestion(field.text, field.selection.start, query, suggestion))
    }

    val topRadius = if (reply == null) YapRadius.sm else 0.dp
    val inputShape = RoundedCornerShape(topRadius, topRadius, YapRadius.sm, YapRadius.sm)
    Box(modifier) {
        Column {
            reply?.let { ReplyBar(it, onCancelReply) }
            Row(
                Modifier.fillMaxWidth()
                    .clip(inputShape)
                    .background(colors.bgSurface)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                YapIconButton(
                    FontAwesomeIcons.Solid.Plus,
                    stringResource(Res.string.desc_attach),
                    onAttach,
                    Modifier.padding(end = 8.dp).size(LineHeight),
                    size = IconSize,
                    tint = colors.textMuted,
                    padding = (LineHeight - IconSize) / 2,
                )
                BasicTextField(
                    value = field,
                    onValueChange = { edited ->
                        val next = keepReferencesWhole(field, edited)
                        if (fits(next.text)) {
                            field = next
                            if (next.text != value) onValueChange(next.text)
                        }
                    },
                    visualTransformation = references,
                    modifier = Modifier.weight(1f).heightIn(min = LineHeight, max = 160.dp)
                        .focusRequester(focus)
                        .onPreviewKeyEvent { ev ->
                            // Key-down only: press and release would both act. Numpad Enter is its own key.
                            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            if (suggestions.isNotEmpty()) {
                                when {
                                    ev.key == Key.DirectionDown -> selected = (current + 1) % suggestions.size
                                    ev.key == Key.DirectionUp -> selected =
                                        (current - 1 + suggestions.size) % suggestions.size

                                    isConfirmKeyPress(ev.key) || ev.key == Key.Tab -> pick(suggestions[current])
                                    ev.key == Key.Escape -> dismissedAt = active?.start
                                    else -> return@onPreviewKeyEvent false
                                }
                                return@onPreviewKeyEvent true
                            }
                            if (reply != null && ev.key == Key.Escape) {
                                onCancelReply()
                                return@onPreviewKeyEvent true
                            }
                            if (!isConfirmKeyPress(ev.key)) return@onPreviewKeyEvent false
                            val send = if (sendWithEnter) !ev.isShiftPressed else ev.isCtrlPressed || ev.isMetaPressed
                            if (send) onSend()
                            send
                        },
                    textStyle = yapType.bodyMd.copy(color = colors.textDefault),
                    cursorBrush = SolidColor(colors.textDefault),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            if (field.text.isEmpty()) {
                                BasicText(
                                    stringResource(Res.string.chat_composer_hint, title),
                                    style = yapType.bodyMd.copy(color = colors.textPlaceholder),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
                val used = field.text.encodeToByteArray().size
                if (showCharCount && used > maxBytes * 0.9) {
                    BasicText(
                        "$used / $maxBytes",
                        style = yapType.bodyXs.copy(color = if (used > maxBytes) colors.danger else colors.textMuted),
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                YapIconButton(
                    FontAwesomeIcons.Regular.Smile,
                    stringResource(Res.string.desc_emoji_picker),
                    { pickerOpen = !pickerOpen },
                    Modifier.padding(start = 8.dp).size(LineHeight),
                    size = IconSize,
                    tint = if (pickerOpen) colors.textStrong else colors.textMuted,
                    padding = (LineHeight - IconSize) / 2,
                )
            }
        }
        if (suggestions.isNotEmpty()) {
            SuggestionPopup(suggestions, current, onHover = { selected = it }, onPick = ::pick)
        }
        if (pickerOpen) {
            EmojiPickerPopup(
                onPick = {
                    apply(insertText(field.text, field.selection.start, field.selection.end, it.char))
                    pickerOpen = false
                    focus.requestFocus()
                },
                onDismiss = {
                    pickerOpen = false
                    focus.requestFocus()
                },
            )
        }
    }
}

/** The strip above the input while replying: who is quoted, and an X to drop the reply. */
@Composable
private fun ReplyBar(target: ReplyTarget, onCancel: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(topStart = YapRadius.sm, topEnd = YapRadius.sm))
            .background(colors.bgSurfaceHigh)
            .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            stringResource(Res.string.reply_replying_to, target.authorName),
            style = yapType.bodyXs.copy(color = colors.textSubtle),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        YapIconButton(
            FontAwesomeIcons.Solid.Times,
            stringResource(Res.string.reply_cancel),
            onCancel,
            Modifier.size(LineHeight),
            size = ReplyIconSize,
            tint = colors.textMuted,
            padding = (LineHeight - ReplyIconSize) / 2,
        )
    }
}
