package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowDown
import compose.icons.fontawesomeicons.solid.FileAlt
import compose.icons.fontawesomeicons.solid.Images
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.Undo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapActionList
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.files.AttachTray
import org.yapyap.gui.files.AttachedFile
import org.yapyap.gui.files.OutgoingAction
import org.yapyap.gui.files.OutgoingRow
import org.yapyap.gui.files.OutgoingSendRow
import org.yapyap.gui.platform.fileDropTarget
import org.yapyap.gui.platform.pickPhotos
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.prefs.ChatPrefs
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.session.IncomingShare
import org.yapyap.gui.state.ChatController
import org.yapyap.gui.state.MarkController
import org.yapyap.gui.state.PendingState
import org.yapyap.gui.state.QuoteCache
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.gui.state.seesNewest
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.message.RoomUnread
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_unblock
import yapyap.composeapp.generated.resources.chat_dismiss
import yapyap.composeapp.generated.resources.chat_empty_body
import yapyap.composeapp.generated.resources.chat_jump_to_present
import yapyap.composeapp.generated.resources.chat_loading_new
import yapyap.composeapp.generated.resources.chat_newer_content
import yapyap.composeapp.generated.resources.chat_not_sent
import yapyap.composeapp.generated.resources.chat_retry
import yapyap.composeapp.generated.resources.chat_sending
import yapyap.composeapp.generated.resources.chat_typing_many
import yapyap.composeapp.generated.resources.chat_typing_one
import yapyap.composeapp.generated.resources.chat_typing_two
import yapyap.composeapp.generated.resources.chat_unblock_to_message
import yapyap.composeapp.generated.resources.chat_unwakeable
import yapyap.composeapp.generated.resources.drop_to_attach
import yapyap.composeapp.generated.resources.pick_source_files
import yapyap.composeapp.generated.resources.pick_source_photos
import kotlin.time.Duration.Companion.milliseconds

/** Asks the chat view to bring a message of the room into view; a new instance is a new request, even for the same id. */
class MessageJump(val messageId: MessageId)

@Composable
fun ChatView(
    runtime: OrchestratorRuntime,
    quotes: QuoteCache,
    roomId: RoomId,
    title: String,
    /** The title is the members' names of an unnamed group room ([RoomTitle]). */
    memberTitled: Boolean,
    /** Whose picture leads the title; null in a group ([ChatHeader]). */
    person: HeaderPerson?,
    localId: AccountId?,
    names: Map<AccountId, String>,
    /** The name colours the roles of a space give their holders; empty outside a space. */
    nameColours: Map<AccountId, Color>,
    availability: Map<AccountId, ShownStatus>,
    maxBytes: Int,
    keepCopyMaxBytes: Long,
    onError: (String) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    activePanel: SidePanelKind?,
    onOpenThreads: () -> Unit,
    onOpenPinned: () -> Unit,
    /** Null in the account's own room, which has no other member. */
    onOpenMembers: (() -> Unit)?,
    onOpenSearch: () -> Unit,
    /** Leaves the room; null where it cannot be left (a room of a space). */
    onLeave: (() -> Unit)?,
    onCloseView: () -> Unit,
    /** The user has seen everything the room holds. */
    onMarkRead: () -> Unit,
    /** Publishes the room's reactions and pins. */
    marks: MarkController,
    /** What the local account may do here: the composer, reactions and pins follow it. */
    access: RoomAccess,
    /** Where the room is listed: only a Main room signals and shows typing. */
    placement: RoomPlacement,
    /** The blocked account of a DM: its composer is replaced by an Unblock notice. Null in every other room. */
    blockedAccount: AccountId?,
    onUnblock: (AccountId) -> Unit,
    persistDraft: (String) -> Unit,
    initialDraft: String,
    /** The files waiting in the tray, kept like the draft but only while the app runs; [initialTray] as last given. */
    keepTray: (List<AttachedFile>) -> Unit,
    initialTray: List<AttachedFile>,
    modifier: Modifier = Modifier,
    chatPrefs: ChatPrefs = ChatPrefs(),
    onAuthorClick: (AccountId) -> Unit = {},
    /**
     * Opens the thread of `rootId`; `createName` is a suggested title when the thread does not exist yet,
     * `anchor` a message of the thread to open it around.
     */
    onOpenThread: (rootId: MessageId, createName: String?, anchor: MessageId?) -> Unit = { _, _, _ -> },
    /** Shows a neutral toast. */
    onNotice: (String) -> Unit = {},
    /** What the user has not read in this room; null when there is nothing. */
    unread: RoomUnread? = null,
    /** False while the unread messages have not been counted yet, right after the start. */
    unreadCounted: Boolean = true,
    /** Whether the user can be looking at the chat, in the focused window with nothing over it: only then is it read. */
    inView: Boolean = true,
    /** Whether to say that the room's newest messages are still being fetched. */
    loadingNewest: Boolean = false,
    /** Whether to say that nobody can notify the other member's phone of the message waiting for it (DMs only). */
    unwakeable: Boolean = false,
    /** Brings the message of the newest request into view, wherever it is in the room's history. */
    jumpTo: MessageJump? = null,
    mentionMembers: List<MentionCandidate> = emptyList(),
    roomRefs: List<RoomCandidate> = emptyList(),
    trailingOverlay: @Composable BoxScope.() -> Unit = {},
    /** The room's call as a slim bar under the header ([CallRoomBar]); null when there is none. */
    callBar: (@Composable () -> Unit)? = null,
    /** Whether the chat has the width of a phone's in a wider window (beside a call): its header is then short. */
    narrow: Boolean = false,
    /** Starts or joins the room's call from the header; null hides the button. */
    onStartCall: (() -> Unit)? = null,
    /** Whether the timeline shows call log lines (DMs and group DMs; never voice channels). */
    callLines: Boolean = false,
    /** Whether the room has a call right now: its last logged call is still going. */
    callLive: Boolean = false,
    /** Returns to the room list from a chat stacked over it (Compact and Medium windows); null when beside it. */
    onBack: (() -> Unit)? = null,
    /** Content shared from another app into this room: taken once, then [onShareTaken] lets the shell drop it. */
    share: IncomingShare? = null,
    onShareTaken: () -> Unit = {},
    /** Whether the room holds content only a newer app version can read. */
    newerContent: Boolean = false,
) {
    val colors = yapColors
    val compact = LocalWidthClass.current == WidthClass.Compact
    val scope = rememberCoroutineScope()
    val currentLocalId by rememberUpdatedState(localId)
    val currentNames by rememberUpdatedState(names)
    val currentOnError by rememberUpdatedState(onError)
    val controller = remember(roomId) {
        ChatController(
            scope, runtime.messaging, roomId,
            localId = { currentLocalId },
            resolveName = { currentNames[it] },
            onError = { currentOnError(it) },
            tray = initialTray,
        )
    }
    DisposableEffect(controller) {
        controller.start()
        onDispose { controller.dispose() }
    }
    val ui by controller.state.collectAsState()
    val roomNames = remember(roomRefs) { roomRefs.associate { it.roomId to it.name } }

    var composer by remember(roomId) { mutableStateOf(initialDraft) }
    val listState = rememberLazyListState()
    val rowHeights = remember(roomId) { RowHeights() }
    val end = rememberEndFollowState(roomId)
    // While newer messages are not loaded the list ends before the present, so it never follows the end.
    val atPresent = !ui.hasMoreNewer

    // The prefs controller debounces the writes.
    LaunchedEffect(composer) {
        persistDraft(composer)
    }
    LaunchedEffect(ui.tray) { keepTray(ui.tray) }
    // The files go to the tray and the text after the draft; nothing is sent until the user sends it.
    LaunchedEffect(controller, share) {
        val incoming = share ?: return@LaunchedEffect
        controller.attach(incoming.files, keepCopyMaxBytes)
        incoming.text?.let { text -> composer = if (composer.isBlank()) text else "$composer $text" }
        onShareTaken()
    }

    // The NEW divider stays where it was when the room opened until it is closed, though reading clears the mark.
    var firstUnread by remember(roomId) { mutableStateOf<MessageId?>(null) }
    var dividerPlaced by remember(roomId) { mutableStateOf(false) }
    LaunchedEffect(roomId, unreadCounted) {
        if (unreadCounted && !dividerPlaced) {
            firstUnread = unread?.first
            dividerPlaced = true
        }
    }
    var startedJump by remember(roomId) { mutableStateOf<MessageJump?>(null) }
    LaunchedEffect(jumpTo) {
        jumpTo?.let { controller.jumpTo(it.messageId) }
        startedJump = jumpTo
    }
    val jumping by controller.jumping.collectAsState()
    // Read only what the user can have seen: the newest messages, on screen for a moment.
    val seen = seesNewest(
        inView = inView,
        atPresent = atPresent,
        pinnedToEnd = end.pinnedToEnd,
        laidOut = ui.items.isNotEmpty(),
        // The view knows of a jump before the controller does.
        jumping = jumping || startedJump != jumpTo,
    )
    val currentUnread by rememberUpdatedState(unread)
    val currentOnMarkRead by rememberUpdatedState(onMarkRead)
    LaunchedEffect(roomId, seen) {
        if (!seen) return@LaunchedEffect
        snapshotFlow { currentUnread }.filterNotNull().collect {
            delay(SEEN_AFTER)
            currentOnMarkRead()
        }
    }
    val calls = remember(ui.calls, localId, callLive, callLines) {
        if (callLines) CallLogReader.read(ui.calls, localId, callLive) else emptyMap()
    }
    val rows = remember(ui.items, firstUnread, calls) { groupItems(ui.items, firstUnread, calls) }
    // The jump pill, and a message of one's own: whoever sends it wants to see it, however far up they were.
    val toPresent: () -> Unit = {
        end.follow()
        if (atPresent) scope.launch { end.scrollToEnd(listState) } else controller.jumpToPresent()
    }
    MessageWindowScrollEffects(
        listState = listState,
        rows = rows,
        atPresent = atPresent,
        scrollTarget = ui.scrollTarget,
        end = end,
        key = roomId,
        followKey = Triple(ui.items.lastOrNull()?.messageId, ui.pending.size, ui.sends.size),
        followable = ui.items.isNotEmpty() || ui.pending.isNotEmpty() || ui.sends.isNotEmpty(),
        onLoadOlder = controller::loadOlder,
        onLoadNewer = controller::loadNewer,
        onScrolled = controller::scrolled,
    )

    var replyTarget by remember(roomId) { mutableStateOf<ReplyTarget?>(null) }
    val display = LocalUiPreferences.current.prefs.collectAsState().value.appearance.messageDisplay
    val quoteOf = rememberQuoteOf(quotes, ui.items)
    val messageContext = remember(
        names, nameColours, availability, localId, roomNames, chatPrefs.timestamps24h, quoteOf, ui.highlighted, calls,
        marks, access, display,
    ) {
        MessageContext(
            names, availability, localId, roomNames, chatPrefs.timestamps24h, quoteOf,
            nameColours = nameColours,
            flashed = ui.highlighted,
            calls = calls,
            marks = marks,
            access = access,
            display = display,
        )
    }
    val messageCallbacks = remember(onAuthorClick, onRoomRef, onError, onNotice, onOpenThread, controller) {
        MessageCallbacks(
            onAuthorClick = onAuthorClick,
            onRoomRef = onRoomRef,
            onError = onError,
            onNotice = onNotice,
            // A message inside a thread opens that thread, anchored on it; any other one is in this chat.
            onOpen = { item ->
                item.threadRoot?.let { onOpenThread(it, null, item.messageId) } ?: controller.jumpTo(item.messageId)
            },
            onReply = { replyTarget = it },
            onCreateThread = { id, name -> onOpenThread(id, name, null) },
            onOpenThread = { id, name -> onOpenThread(id, name, null) },
        )
    }

    var dropHovered by remember(roomId) { mutableStateOf(false) }
    val canAttach = access.canWrite && !LocalReadOnly.current
    val photoPicker = LocalCapabilities.current.photoPicker
    val openSheet = LocalOpenSheet.current
    val attachSources = listOf(
        ContextMenuItem(FontAwesomeIcons.Solid.Images, stringResource(Res.string.pick_source_photos)) {
            controller.attachFromPicker(keepCopyMaxBytes, ::pickPhotos)
        },
        ContextMenuItem(FontAwesomeIcons.Solid.FileAlt, stringResource(Res.string.pick_source_files)) {
            controller.attachFromPicker(keepCopyMaxBytes)
        },
    )

    Box(
        modifier.fillMaxSize()
            .fileDropTarget(
                onHover = { dropHovered = it && canAttach },
                onDrop = { if (canAttach) controller.attach(it, keepCopyMaxBytes) },
            ),
    ) {
        MessagePane(
            rows = rows,
            context = messageContext,
            callbacks = messageCallbacks,
            listState = listState,
            rowHeights = rowHeights,
            showJumpToPresent = !end.nearEnd || !atPresent,
            onJumpToPresent = toPresent,
            header = {
                Column {
                    ChatHeader(
                        title,
                        memberTitled,
                        person,
                        activePanel,
                        onOpenThreads,
                        onOpenPinned,
                        onOpenMembers,
                        onOpenSearch,
                        onLeave,
                        onCloseView,
                        onStartCall = onStartCall,
                        onBack = onBack,
                        narrow = narrow,
                    )
                    callBar?.invoke()
                    if (newerContent) NewerContentNotice()
                }
            },
            empty = if (rows.isEmpty() && ui.pending.isEmpty() && ui.sends.isEmpty()) ({ EmptyRoom(title) }) else null,
            listFooter = {
                items(ui.sends, key = { "send:${it.sendId}" }) { send ->
                    OutgoingSendRow(
                        send,
                        onCancel = { controller.dismissSend(send.sendId) },
                        onRetry = { controller.retrySend(send.sendId) },
                        onDismiss = { controller.dismissSend(send.sendId) },
                    )
                }
                items(ui.pending, key = { "pending:${it.localKey}" }) { p ->
                    when (val state = p.state) {
                        PendingState.Sending -> OutgoingRow(
                            p.text,
                            stringResource(Res.string.chat_sending),
                            colors.textMuted,
                            actions = emptyList(),
                        )

                        is PendingState.Failed -> OutgoingRow(
                            p.text,
                            stringResource(Res.string.chat_not_sent, state.reason),
                            colors.danger,
                            actions = listOf(
                                OutgoingAction(
                                    stringResource(Res.string.chat_retry),
                                    FontAwesomeIcons.Solid.Undo,
                                ) { controller.retryPending(p.localKey, maxBytes) },
                            ),
                        )
                    }
                }
            },
            // The narrow-window member overlay renders here, not at the shell root: the list area ends
            // exactly where the composer begins, so the panel's bottom edge clears it with no measurement.
            overlay = trailingOverlay,
            bottom = {
                if (loadingNewest) QuietLine(stringResource(Res.string.chat_loading_new))
                if (unwakeable) QuietLine(stringResource(Res.string.chat_unwakeable))
                ui.openError?.let { ErrorLine(it) }
                ui.sendError?.let { ErrorLine(it, onDismiss = controller::dismissSendError) }
                if (placement == RoomPlacement.MAIN) TypingIndicator(ui.typingNames)
                val bottomPadding =
                    Modifier.padding(start = BOTTOM_CARD_INSET, end = BOTTOM_CARD_INSET, bottom = BOTTOM_CARD_INSET, top = 4.dp)
                if (blockedAccount != null) {
                    UnblockNotice(onUnblock = { onUnblock(blockedAccount) }, modifier = bottomPadding)
                } else if (access.canWrite) {
                    if (ui.tray.isNotEmpty()) {
                        AttachTray(
                            ui.tray,
                            onKeepCopyChange = controller::setKeepCopy,
                            onRemove = controller::removeAttached,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = BOTTOM_CARD_INSET, vertical = 4.dp),
                        )
                    }
                    ChatComposer(
                        value = composer,
                        onValueChange = {
                            composer = it
                            // Typing is told only to a conversation on Main: reading a request does not reveal itself.
                            if (placement == RoomPlacement.MAIN) controller.onComposerTyped()
                        },
                        title = title,
                        maxBytes = maxBytes,
                        showCharCount = chatPrefs.showCharCount,
                        sendWithEnter = chatPrefs.enterSends(touchInput()),
                        onSend = {
                            val sent = composer
                            controller.send(sent, maxBytes, replyTarget?.messageId) {
                                if (composer == sent) composer = ""
                                replyTarget = null
                                toPresent()
                            }
                        },
                        reply = replyTarget,
                        onCancelReply = { replyTarget = null },
                        onAttach = {
                            if (photoPicker) {
                                openSheet { dismiss -> YapActionList(attachSources, dismiss) }
                            } else {
                                controller.attachFromPicker(keepCopyMaxBytes)
                            }
                        },
                        members = mentionMembers,
                        rooms = roomRefs,
                        hasAttachments = ui.tray.isNotEmpty(),
                        onPasteFiles = { read -> controller.attachPasted(keepCopyMaxBytes, read) },
                        modifier = Modifier.fillMaxWidth().then(bottomPadding),
                    )
                } else {
                    ReadOnlyNotice(archived = access.archived, modifier = bottomPadding)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (dropHovered) DropOverlay()
    }
}

/** How long the newest messages are on screen before they count as read; a room only passed through stays unread. */
private val SEEN_AFTER = 500.milliseconds

/** A muted line above the composer that says how things stand. */
@Composable
private fun QuietLine(text: String) {
    BasicText(
        text,
        style = yapType.bodyXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/** The pill floating over the bottom of a message list while the view is away from the newest message. */
@Composable
internal fun JumpToPresent(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier.shadow(8.dp, shape)
            .clip(shape)
            .background(colors.brand)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 14.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(FontAwesomeIcons.Solid.ArrowDown, null, Modifier.size(12.dp), colors.onBrand)
        Spacer(Modifier.width(8.dp))
        BasicText(
            stringResource(Res.string.chat_jump_to_present),
            style = yapType.bodySmMedium.copy(color = colors.onBrand),
        )
    }
}

/** Stands where the composer would be in a DM with an account the local account blocked. */
@Composable
private fun UnblockNotice(onUnblock: () -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    Row(
        modifier.bottomCard(colors.bgSurface).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            stringResource(Res.string.chat_unblock_to_message),
            style = yapType.bodyMd.copy(color = colors.textMuted),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        YapButton(
            stringResource(Res.string.account_unblock),
            onClick = onUnblock,
            variant = YapButtonVariant.Secondary,
            enabled = !LocalReadOnly.current,
            modifier = Modifier.defaultMinSize(minHeight = 48.dp),
        )
    }
}

@Composable
private fun DropOverlay() {
    Box(Modifier.fillMaxSize().background(yapColors.scrim), contentAlignment = Alignment.Center) {
        BasicText(
            stringResource(Res.string.drop_to_attach),
            style = yapType.headingLg.copy(color = yapColors.textStrong),
        )
    }
}

@Composable
private fun ErrorLine(message: String, onDismiss: (() -> Unit)? = null) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(message, style = yapType.bodyXs.copy(color = colors.danger), modifier = Modifier.weight(1f))
        if (onDismiss != null) {
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.chat_dismiss),
                onDismiss,
                size = 10.dp,
                tint = colors.textSubtle,
                padding = 4.dp,
            )
        }
    }
}

/** Sits directly above the composer; a fixed 22 dp slot so the composer never jumps. */
@Composable
private fun TypingIndicator(names: List<String>) {
    Box(Modifier.fillMaxWidth().height(22.dp).padding(horizontal = 16.dp)) {
        if (names.isNotEmpty()) {
            BasicText(
                when (names.size) {
                    1 -> stringResource(Res.string.chat_typing_one, names[0])
                    2 -> stringResource(Res.string.chat_typing_two, names[0], names[1])
                    else -> stringResource(Res.string.chat_typing_many)
                },
                style = yapType.bodyXs.copy(color = yapColors.textMuted),
            )
        }
    }
}

@Composable
private fun NewerContentNotice() {
    BasicText(
        stringResource(Res.string.chat_newer_content),
        style = yapType.bodyXs.copy(color = yapColors.warning),
        modifier = Modifier.fillMaxWidth().background(yapColors.bgSurfaceHigh)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun EmptyRoom(title: String) {
    val colors = yapColors
    Column(Modifier.fillMaxSize().padding(32.dp)) {
        Spacer(Modifier.weight(1f))
        BasicText(title, style = yapType.headingXxl.copy(color = colors.textStrong))
        BasicText(
            stringResource(Res.string.chat_empty_body),
            style = yapType.bodySm.copy(color = colors.textMuted),
            modifier = Modifier.padding(top = 8.dp),
        )
        Spacer(Modifier.weight(2f))
    }
}
