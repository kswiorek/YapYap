package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Smile
import compose.icons.fontawesomeicons.solid.PaperPlane
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.isConfirmKeyPress
import org.yapyap.gui.composer.ComposerEdit
import org.yapyap.gui.composer.ComposerPreview
import org.yapyap.gui.composer.ComposerSuggestion
import org.yapyap.gui.composer.Emoji
import org.yapyap.gui.composer.EmojiPicker
import org.yapyap.gui.composer.EmojiPickerPopup
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.PreviewToggle
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.composer.SuggestionPopup
import org.yapyap.gui.composer.activeQuery
import org.yapyap.gui.composer.applySuggestion
import org.yapyap.gui.composer.insertText
import org.yapyap.gui.composer.suggestionsFor
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.mentions.ReferenceTransformation
import org.yapyap.gui.mentions.keepReferencesWhole
import org.yapyap.gui.platform.FilePasteArea
import org.yapyap.gui.platform.PasteFiles
import org.yapyap.gui.platform.clipboardHasFiles
import org.yapyap.gui.platform.readClipboardFiles
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_composer_hint
import yapyap.composeapp.generated.resources.composer_read_only
import yapyap.composeapp.generated.resources.desc_attach
import yapyap.composeapp.generated.resources.desc_emoji_picker
import yapyap.composeapp.generated.resources.desc_send
import yapyap.composeapp.generated.resources.reply_cancel
import yapyap.composeapp.generated.resources.reply_replying_to

/** How far past [ChatComposer]'s `maxBytes` the field still takes input, so an over-long paste shows its count in red. */
private const val OVERFLOW_SLACK_BYTES = 512

/** The emoji sheet on a Compact window is at most this tall (a sheet stops at 85 % of the window anyway). */
internal val EmojiSheetHeight = 420.dp

/** One line of the composer: the buttons fill this height so their icons centre on the first line. */
private val LineHeight = 24.dp

/** On touch the buttons are touch targets, and the input is as tall so its first line centres on them. */
private val TouchTarget = 48.dp

/** The composer's icon glyphs: the attach, emoji and send buttons, and the reply bar's dismiss. */
private val IconSize = 18.dp
private val TouchIconSize = 20.dp
private val ReplyIconSize = 12.dp

/**
 * The message input with its attach and emoji buttons and byte counter. [onSend] fires on Enter (or
 * Ctrl/Cmd+Enter when [sendWithEnter] is off, and Enter is a newline); Shift+Enter inserts a newline. On touch a send
 * button sends too; it is lit while there is text or [hasAttachments].
 *
 * Typing `@`, `#` or `:xx` at a word start opens an autocomplete popup over [members], [rooms] or the
 * emoji table; while it is open Up/Down/Enter/Tab/Esc drive it and Enter never sends. The emoji
 * picker is a popup above the composer, and a sheet on a Compact window.
 *
 * While the text has formatting a small checkbox offers a preview of it above the input; the choice is a preference.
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
    /** Files wait in the attach tray: the touch send button is lit without text. */
    hasAttachments: Boolean = false,
    /** Takes pasted files; null where only text can be pasted. */
    onPasteFiles: PasteFiles? = null,
) {
    val colors = yapColors
    val touch = touchInput()
    if (LocalReadOnly.current) {
        BasicText(
            stringResource(Res.string.composer_read_only),
            style = yapType.bodySm.copy(color = colors.textMuted),
            modifier = modifier.bottomCard(colors.bgSurface).wrapContentHeight()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
        return
    }
    val compact = LocalWidthClass.current == WidthClass.Compact
    val openSheet = LocalOpenSheet.current
    val buttonSize = if (touch) TouchTarget else LineHeight
    val iconSize = if (touch) TouchIconSize else IconSize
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

    fun insertEmoji(emoji: Emoji) {
        apply(insertText(field.text, field.selection.start, field.selection.end, emoji.char))
        focus.requestFocus()
    }
    val currentInsertEmoji by rememberUpdatedState(::insertEmoji)

    fun toggleEmoji() {
        if (!compact) {
            pickerOpen = !pickerOpen
            return
        }
        openSheet { dismiss ->
            EmojiPicker(
                onPick = {
                    dismiss()
                    currentInsertEmoji(it)
                },
                focusSearch = false,
                modifier = Modifier.fillMaxWidth().heightIn(max = EmojiSheetHeight).fillMaxHeight(),
            )
        }
    }

    val preferences = LocalUiPreferences.current
    val prefs by preferences.prefs.collectAsState()
    val formatted = remember(field.text) { DiscordMarkdownTransformer.hasFormatting(field.text) }
    val previewed = formatted && prefs.chat.previewFormatting

    Box(modifier) {
        Column {
            if (previewed) ComposerPreview(field.text, members, rooms)
            Column(Modifier.bottomCard(colors.bgSurface, minHeight = 0.dp)) {
                reply?.let { ReplyBar(it, onCancelReply, if (touch) TouchTarget else LineHeight) }
                Row(
                    // With one line the box is as tall as the user panel beside it.
                    Modifier.fillMaxWidth()
                        .padding(horizontal = if (touch) 0.dp else 12.dp, vertical = if (touch) 0.dp else 16.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    YapIconButton(
                        FontAwesomeIcons.Solid.Plus,
                        stringResource(Res.string.desc_attach),
                        onAttach,
                        Modifier.padding(end = if (touch) 0.dp else 8.dp).size(buttonSize),
                        size = iconSize,
                        tint = colors.textMuted,
                        padding = (buttonSize - iconSize) / 2,
                    )
                    FilePasteArea(onPasteFiles) { pasting ->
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
                            // Most soft keyboards send no key press for Enter: they do the field's action, by default a newline.
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = if (touch && sendWithEnter) ImeAction.Send else ImeAction.Default,
                            ),
                            keyboardActions = KeyboardActions(
                                onSend = { if (suggestions.isNotEmpty()) pick(suggestions[current]) else onSend() },
                            ),
                            modifier = pasting.weight(1f).heightIn(min = buttonSize, max = 160.dp)
                                .focusRequester(focus)
                                .onPreviewKeyEvent { ev ->
                                    // Key-down only: press and release would both act. Numpad Enter is its own key.
                                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    // With Shift it is the system's "paste as text".
                                    val paste = ev.key == Key.V && (ev.isCtrlPressed || ev.isMetaPressed) &&
                                            !ev.isShiftPressed && !ev.isAltPressed
                                    if (paste) {
                                        if (onPasteFiles == null || !clipboardHasFiles()) return@onPreviewKeyEvent false
                                        onPasteFiles(::readClipboardFiles)
                                        return@onPreviewKeyEvent true
                                    }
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
                                    when {
                                        send -> onSend()
                                        // The text field's key mapping has no command for Shift+Enter: the newline is ours.
                                        ev.isShiftPressed -> apply(
                                            insertText(field.text, field.selection.start, field.selection.end, "\n"),
                                        )

                                        else -> return@onPreviewKeyEvent false
                                    }
                                    true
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
                    }
                    val used = field.text.encodeToByteArray().size
                    if (showCharCount && used > maxBytes * 0.9) {
                        BasicText(
                            "$used / $maxBytes",
                            style = yapType.bodyXs.copy(color = if (used > maxBytes) colors.danger else colors.textMuted),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                    if (formatted) {
                        PreviewToggle(
                            checked = previewed,
                            onCheckedChange = { on ->
                                preferences.update { it.copy(chat = it.chat.copy(previewFormatting = on)) }
                            },
                            modifier = Modifier.padding(start = 8.dp).heightIn(min = buttonSize),
                        )
                    }
                    YapIconButton(
                        FontAwesomeIcons.Regular.Smile,
                        stringResource(Res.string.desc_emoji_picker),
                        ::toggleEmoji,
                        Modifier.padding(start = if (touch) 0.dp else 8.dp).size(buttonSize),
                        size = iconSize,
                        tint = if (pickerOpen) colors.textStrong else colors.textMuted,
                        padding = (buttonSize - iconSize) / 2,
                    )
                    if (touch) {
                        YapIconButton(
                            FontAwesomeIcons.Solid.PaperPlane,
                            stringResource(Res.string.desc_send),
                            onSend,
                            Modifier.size(buttonSize),
                            size = iconSize,
                            tint = if (field.text.isNotBlank() || hasAttachments) colors.brand else colors.textMuted,
                            padding = (buttonSize - iconSize) / 2,
                        )
                    }
                }
            }
        }
        if (suggestions.isNotEmpty()) {
            SuggestionPopup(suggestions, current, onHover = { selected = it }, onPick = ::pick)
        }
        if (pickerOpen) {
            EmojiPickerPopup(
                onPick = {
                    pickerOpen = false
                    insertEmoji(it)
                },
                onDismiss = {
                    pickerOpen = false
                    focus.requestFocus()
                },
            )
        }
    }
}

/** The strip above the input while replying: who is quoted, and an X ([buttonSize] square) to drop the reply. */
@Composable
private fun ReplyBar(target: ReplyTarget, onCancel: () -> Unit, buttonSize: Dp) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth()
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
            Modifier.size(buttonSize),
            size = ReplyIconSize,
            tint = colors.textMuted,
            padding = (buttonSize - ReplyIconSize) / 2,
        )
    }
}
