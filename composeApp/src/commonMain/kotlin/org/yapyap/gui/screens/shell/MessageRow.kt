package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Smile
import compose.icons.fontawesomeicons.solid.ArrowRight
import compose.icons.fontawesomeicons.solid.Comments
import compose.icons.fontawesomeicons.solid.Copy
import compose.icons.fontawesomeicons.solid.EllipsisH
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.Hashtag
import compose.icons.fontawesomeicons.solid.Pen
import compose.icons.fontawesomeicons.solid.Reply
import compose.icons.fontawesomeicons.solid.Thumbtack
import compose.icons.fontawesomeicons.solid.Trash
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.FloatingSurface
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapActionList
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.composer.EmojiPicker
import org.yapyap.gui.composer.EmojiPickerPopup
import org.yapyap.gui.embeds.hidePreviewsAction
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.files.attachmentMenuItems
import org.yapyap.gui.files.formatBytes
import org.yapyap.gui.files.rememberFileActions
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.state.Mark
import org.yapyap.gui.state.MarkKey
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.MessageAttachment
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.embed_hide_all
import yapyap.composeapp.generated.resources.msg_action_add_reaction
import yapyap.composeapp.generated.resources.msg_action_copy_id
import yapyap.composeapp.generated.resources.msg_action_copy_text
import yapyap.composeapp.generated.resources.msg_action_create_thread
import yapyap.composeapp.generated.resources.msg_action_delete
import yapyap.composeapp.generated.resources.msg_action_edit
import yapyap.composeapp.generated.resources.msg_action_jump
import yapyap.composeapp.generated.resources.msg_action_more
import yapyap.composeapp.generated.resources.msg_action_pin
import yapyap.composeapp.generated.resources.msg_action_reply
import yapyap.composeapp.generated.resources.msg_action_soon
import yapyap.composeapp.generated.resources.msg_action_unpin
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.thread_default_name
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import kotlin.math.roundToInt
import kotlin.time.Instant

private val ToolbarButtonSize = 24.dp
private val MenuWidthEstimate = 220.dp
private val NoMarks: StateFlow<Map<MarkKey, Mark>> = MutableStateFlow(emptyMap())

/**
 * One message as its own hover and right-click target: the author header and avatar on the first
 * message of a group, the reply quote above it, the thread chip below, a floating toolbar on hover
 * and the action menu on right-click or the toolbar's More. On touch a long-press opens the same
 * actions in a sheet, led by the link's when it lands on one. The [MessageContext.surface] picks what
 * is offered: a search result has no toolbar or thread chip, and a click on it opens the message.
 */
@Composable
internal fun MessageRow(
    item: MessageDisplayItem.Text,
    showHeader: Boolean,
    context: MessageContext,
    callbacks: MessageCallbacks,
) {
    val colors = yapColors
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    val marks = context.marks
    val pending by remember(marks) { marks?.marks ?: NoMarks }.collectAsState()
    val reactions = remember(item.reactions, pending, item.messageId, context.localId) {
        reactionsWithMarks(item.reactions, pending, item.messageId, context.localId)
    }
    val pinned = pending[MarkKey.Pin(item.messageId)]?.desired ?: item.pinned
    val density = LocalDensity.current
    val own = item.accountId == context.localId
    val name = context.names[item.accountId] ?: stringResource(Res.string.room_unknown_user)
    val threadFallback = stringResource(Res.string.thread_default_name)
    val soonText = stringResource(Res.string.msg_action_soon)
    val references = LocalReferenceNames.current
    val mentionedMe = context.localId != null && MentionMatcher.mentionsMe(item.text, context.localId)
    val active = hovered || menuAt != null
    val surface = context.surface
    // Read-only writes nothing: the row offers the actions of a room that withholds every write.
    val access = if (LocalReadOnly.current) RoomAccess.NONE_SELECTED else context.access
    val toolbarActions = remember(surface, access) { messageToolbarActions(surface, access) }
    val hasText = item.text.isNotEmpty()
    val menuActions = remember(surface, own, hasText, access, pinned) {
        messageMenuActions(surface, own, hasText, access, pinned)
    }
    val openSheet = LocalOpenSheet.current
    val compact = LocalWidthClass.current == WidthClass.Compact
    val pressed = remember { PressedTarget() }
    // Its scope is the row's: the sheet's would end as the sheet closes, before a save dialog returns.
    val fileActions = rememberFileActions(callbacks.onError)
    val files = LocalFilesController.current
    val background = when {
        active -> colors.modHover
        mentionedMe || item.messageId == context.flashed -> colors.mentionRowBg
        else -> Color.Transparent
    }

    fun openMenuFromToolbar() {
        val x = with(density) { (width - MenuWidthEstimate.toPx() - 12.dp.toPx()).toInt() }
        menuAt = IntOffset(maxOf(0, x), with(density) { 30.dp.roundToPx() })
    }

    fun react(key: String, add: Boolean) {
        val published = item.reactions.any { it.key == key && it.includesMe }
        marks?.setReaction(item.messageId, key, add, published)
    }

    // A sheet on Compact, as the composer's emoji picker; the popup above the row elsewhere.
    fun openReactionPicker() {
        if (!compact) {
            pickerOpen = true
            return
        }
        openSheet { dismiss ->
            EmojiPicker(
                onPick = {
                    dismiss()
                    react(it.char, add = true)
                },
                focusSearch = false,
                modifier = Modifier.fillMaxWidth().heightIn(max = EmojiSheetHeight).fillMaxHeight(),
            )
        }
    }

    fun perform(action: MessageAction) {
        when (action) {
            MessageAction.Reply -> callbacks.onReply(ReplyTarget(item.messageId, name))
            MessageAction.CreateThread -> callbacks.onCreateThread(
                item.messageId,
                suggestThreadName(item.text, threadFallback, references)
            )

            // What the person read: references by name, never their ids.
            MessageAction.CopyText -> copyToClipboard(references.resolve(item.text))
            MessageAction.CopyId -> copyToClipboard(item.messageId.value.toString())
            MessageAction.Jump -> callbacks.onOpen(item)
            MessageAction.More -> openMenuFromToolbar()
            MessageAction.AddReaction -> openReactionPicker()
            MessageAction.Pin -> marks?.setPin(item.messageId, add = true, published = item.pinned)
            MessageAction.Unpin -> marks?.setPin(item.messageId, add = false, published = item.pinned)
            MessageAction.Edit, MessageAction.Delete -> callbacks.onNotice(soonText)
        }
    }

    fun openActionSheet() {
        val link = pressed.url
        // An attachment leads with its own actions once it is on this device.
        val file = pressed.attachment?.let { attachment ->
            (files.states.value[attachment.fileId] as? FileState.Available)?.let { attachment to it.source }
        }
        openSheet { dismiss ->
            val hidePreviews = hidePreviewsAction(item.messageId, item.text)
            val items = buildList {
                link?.let { addAll(linkMenuItems(it)) }
                file?.let { (attachment, source) -> addAll(attachmentMenuItems(source, attachment, fileActions)) }
                if (link != null || file != null) add(null)
                addAll(menuItems(menuActions, ::perform))
                hidePreviews?.let {
                    val label = stringResource(Res.string.embed_hide_all)
                    add(ContextMenuItem(FontAwesomeIcons.Solid.EyeSlash, label, onClick = it))
                }
            }
            YapActionList(items, dismiss) {
                ActionSheetHeader(name, item.timestamp, context.timestamps24h, file?.first)
            }
        }
    }
    val longPress by rememberUpdatedState(::openActionSheet)

    Box(
        Modifier.fillMaxWidth().heightIn(min = 28.dp)
            .background(background)
            .hoverable(hover)
            .then(if (surface == MessageSurface.Search) Modifier.clickable { callbacks.onOpen(item) } else Modifier)
            .onSizeChanged { width = it.width }
            .onMessageSecondaryPress { menuAt = IntOffset(it.x.roundToInt(), it.y.roundToInt()) }
            .then(if (touchInput()) Modifier.onTouchLongPress(pressed) { longPress() } else Modifier),
    ) {
        // The text and the attachments record what a touch press lands on, for the long-press sheet.
        CompositionLocalProvider(LocalPressedTarget provides pressed) {
            Column(Modifier.fillMaxWidth().padding(top = if (showHeader) 2.dp else 1.dp, bottom = 1.dp)) {
                item.replyTo?.let { quoted ->
                    DisableSelection {
                        ReplyPreview(
                            context.quoteOf(quoted),
                            context.names,
                            onJump = callbacks.onOpen.takeIf { surface != MessageSurface.Search },
                        )
                    }
                }
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.width(56.dp), contentAlignment = Alignment.TopCenter) {
                        DisableSelection {
                            if (showHeader) {
                                val online =
                                    context.availability[item.accountId]?.let { it == AvailabilityLabel.ONLINE }
                                AccountMenuArea(item.accountId) {
                                    Box {
                                        YapAvatar(item.accountId, name, size = 40.dp)
                                        StatusDot(online, Modifier.align(Alignment.BottomEnd).size(12.dp))
                                    }
                                }
                            } else if (active) {
                                HoverTime(item, context.timestamps24h)
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        if (showHeader) {
                            DisableSelection { MessageHeader(item.accountId, item.timestamp, name, context, callbacks) }
                        }
                        MessageBody(
                            item, context.names, callbacks.onRoomRef, callbacks.onError,
                            Modifier.padding(top = 2.dp, end = 24.dp), context.roomNames, context.highlight,
                        )
                        if (marks != null && reactions.isNotEmpty()) {
                            DisableSelection {
                                ReactionChips(
                                    reactions,
                                    context.names,
                                    onToggle = { key, add -> react(key, add) },
                                    onAdd = ::openReactionPicker,
                                    canReact = access.canReact,
                                    modifier = Modifier.padding(top = 4.dp, end = 24.dp),
                                )
                            }
                        }
                        item.thread?.takeIf { surface == MessageSurface.Chat }?.let { thread ->
                            DisableSelection {
                                ThreadChip(
                                    thread,
                                    context.timestamps24h,
                                    onClick = { callbacks.onOpenThread(thread.rootId, null) },
                                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (active && toolbarActions.isNotEmpty()) {
            DisableSelection {
                MessageToolbar(
                    toolbarActions,
                    onAction = ::perform,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 1.dp, end = 12.dp),
                )
            }
        }
        menuAt?.let { at ->
            YapContextMenu(offset = at, items = menuItems(menuActions, ::perform), onDismiss = { menuAt = null })
        }
        if (pickerOpen) {
            EmojiPickerPopup(
                onPick = {
                    react(it.char, add = true)
                    pickerOpen = false
                },
                onDismiss = { pickerOpen = false },
            )
        }
    }
}

/** The entries of a message's menu, its popup or its sheet: [actions] with their icons and labels; null divides. */
@Composable
private fun menuItems(actions: List<MessageAction?>, perform: (MessageAction) -> Unit): List<ContextMenuItem?> =
    actions.map { action ->
        action?.let {
            ContextMenuItem(
                actionIcon(it),
                actionLabel(it),
                danger = it.danger,
                trailing = if (it.soon) ({ SoonChip() }) else null,
                onClick = { perform(it) },
            )
        }
    }

/**
 * The top of a message's action sheet: who wrote it and when, which a follow-up message shows only on hover, and the
 * name and size of the [file] the press was on, which a pointer sees on hover.
 */
@Composable
private fun ActionSheetHeader(name: String, timestamp: Instant, use24h: Boolean, file: MessageAttachment?) {
    val colors = yapColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                name,
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            BasicText(
                groupStampText(timestamp, use24h),
                style = yapType.bodyXs.copy(color = colors.textMuted),
                maxLines = 1,
            )
        }
        file?.let {
            BasicText(
                "${it.fileName} · ${formatBytes(it.totalBytes)}",
                style = yapType.bodySm.copy(color = colors.textDefault),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** Name and group stamp share a flow row: the stamp drops underneath instead of crushing the name on narrow windows. */
@Composable
internal fun MessageHeader(
    accountId: AccountId,
    timestamp: Instant,
    name: String,
    context: MessageContext,
    callbacks: MessageCallbacks,
) {
    val colors = yapColors
    val nameInteraction = remember { MutableInteractionSource() }
    val nameHovered by nameInteraction.collectIsHoveredAsState()
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        AccountMenuArea(accountId) {
            BasicText(
                name,
                style = yapType.bodyMdMedium.copy(
                    color = when {
                        context.names[accountId] == null -> colors.textMuted
                        else -> context.nameColours[accountId] ?: colors.textStrong
                    },
                    textDecoration = if (nameHovered) TextDecoration.Underline else null,
                ),
                modifier = Modifier.clickable(interactionSource = nameInteraction, indication = null) {
                    callbacks.onAuthorClick(accountId)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicText(
            groupStampText(timestamp, context.timestamps24h),
            style = yapType.bodyXs.copy(color = colors.textMuted),
            maxLines = 1,
        )
    }
}

/** The short time Discord shows in the gutter of a hovered follow-up message. */
@Composable
private fun HoverTime(item: MessageDisplayItem.Text, use24h: Boolean) {
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val time = remember(item.timestamp, use24h, am, pm) { formatTime(item.timestamp, use24h, am, pm) }
    BasicText(
        time,
        style = yapType.bodyXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 4.dp),
        maxLines = 1,
    )
}

@Composable
private fun MessageToolbar(
    actions: List<MessageAction>,
    onAction: (MessageAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    FloatingSurface(modifier) {
        Row(Modifier.padding(2.dp)) {
            actions.forEach { action -> ToolbarButton(action, onAction) }
        }
    }
}

@Composable
private fun ToolbarButton(action: MessageAction, onAction: (MessageAction) -> Unit) {
    val colors = yapColors
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    YapTooltip(actionLabel(action)) {
        Box(
            Modifier.size(ToolbarButtonSize)
                .clip(RoundedCornerShape(YapRadius.xs))
                .background(if (hovered) colors.modActive else Color.Transparent)
                .hoverable(hover)
                .clickable(interactionSource = hover, indication = null, role = Role.Button) { onAction(action) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                actionIcon(action),
                actionLabel(action),
                Modifier.size(14.dp),
                if (hovered) colors.iconHover else colors.iconDefault
            )
        }
    }
}

private fun actionIcon(action: MessageAction): ImageVector = when (action) {
    MessageAction.AddReaction -> FontAwesomeIcons.Regular.Smile
    MessageAction.Reply -> FontAwesomeIcons.Solid.Reply
    MessageAction.CreateThread -> FontAwesomeIcons.Solid.Comments
    MessageAction.More -> FontAwesomeIcons.Solid.EllipsisH
    MessageAction.CopyText -> FontAwesomeIcons.Solid.Copy
    MessageAction.CopyId -> FontAwesomeIcons.Solid.Hashtag
    MessageAction.Jump -> FontAwesomeIcons.Solid.ArrowRight
    MessageAction.Edit -> FontAwesomeIcons.Solid.Pen
    MessageAction.Pin, MessageAction.Unpin -> FontAwesomeIcons.Solid.Thumbtack
    MessageAction.Delete -> FontAwesomeIcons.Solid.Trash
}

@Composable
private fun actionLabel(action: MessageAction): String = stringResource(
    when (action) {
        MessageAction.AddReaction -> Res.string.msg_action_add_reaction
        MessageAction.Reply -> Res.string.msg_action_reply
        MessageAction.CreateThread -> Res.string.msg_action_create_thread
        MessageAction.More -> Res.string.msg_action_more
        MessageAction.CopyText -> Res.string.msg_action_copy_text
        MessageAction.CopyId -> Res.string.msg_action_copy_id
        MessageAction.Jump -> Res.string.msg_action_jump
        MessageAction.Edit -> Res.string.msg_action_edit
        MessageAction.Pin -> Res.string.msg_action_pin
        MessageAction.Unpin -> Res.string.msg_action_unpin
        MessageAction.Delete -> Res.string.msg_action_delete
    },
)

/**
 * What was under the finger when a touch press began on a message: a link (the message's text records it) or an
 * attachment (the message body records it). A long-press on either leads the message's action sheet with its own
 * actions.
 */
internal class PressedTarget {
    var url: String? = null
    var attachment: MessageAttachment? = null
}

/** The [PressedTarget] of the message row around this content; null outside one. */
internal val LocalPressedTarget = staticCompositionLocalOf<PressedTarget?> { null }

/**
 * Calls [onLongPress] on a touch long-press anywhere on the message, its links, name and chips included. The press is
 * not consumed, so a tap still reaches them, and a scroll cancels it; once it fires the rest of the gesture is
 * consumed before the children see it, so the one under the finger takes no click on release. [pressed] is
 * cleared as the press begins, before the text under it records its link.
 */
private fun Modifier.onTouchLongPress(pressed: PressedTarget, onLongPress: () -> Unit): Modifier =
    pointerInput(pressed) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            pressed.url = null
            pressed.attachment = null
            // The children see this press first and may consume it (a link, a name): wait it out, so only a later
            // consumption (a scroll) cancels the long-press.
            awaitPointerEvent(PointerEventPass.Main)
            if (down.type != PointerType.Touch || awaitLongPressOrCancellation(down.id) == null) return@awaitEachGesture
            onLongPress()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }

/**
 * Calls [onPress] with the pointer position on a right-click that nothing below consumed. It runs in
 * the Main pass, children first, so a link's own menu (which consumes the press in the Initial pass)
 * wins and this menu opens everywhere else; it consumes the press so the selection's Copy menu does not open too.
 * Touch has no secondary button, so it never fires there.
 */
private fun Modifier.onMessageSecondaryPress(onPress: (Offset) -> Unit): Modifier =
    pointerInput(onPress) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed) continue
                val change = event.changes.firstOrNull() ?: continue
                if (change.isConsumed) continue
                onPress(change.position)
                change.consume()
            }
        }
    }
