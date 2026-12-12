package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowLeft
import compose.icons.fontawesomeicons.solid.Comments
import compose.icons.fontawesomeicons.solid.Times
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.prefs.ChatPrefs
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.MarkController
import org.yapyap.gui.state.OpenThreadState
import org.yapyap.gui.state.QuoteCache
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.ThreadListEntry
import org.yapyap.gui.state.ThreadsController
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.desc_close_panel
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.threads_composer_title
import yapyap.composeapp.generated.resources.threads_empty_body
import yapyap.composeapp.generated.resources.threads_empty_headline
import yapyap.composeapp.generated.resources.threads_message_count
import yapyap.composeapp.generated.resources.threads_name_placeholder
import yapyap.composeapp.generated.resources.threads_no_replies
import yapyap.composeapp.generated.resources.threads_panel_title
import yapyap.composeapp.generated.resources.threads_root_unavailable
import yapyap.composeapp.generated.resources.threads_unnamed

/** How close to the first or last row the list scrolls before the thread loads older or newer messages. */
private const val LOAD_MORE_THRESHOLD = 3

/**
 * W27: the room's threads, or one open thread with its composer. The open thread's window closes when
 * the panel leaves composition, so switching to another panel never leaves it registered.
 */
@Composable
fun ThreadsPanel(
    controller: ThreadsController,
    quotes: QuoteCache,
    names: Map<AccountId, String>,
    availability: Map<AccountId, AvailabilityLabel>,
    localId: AccountId?,
    roomNames: Map<RoomId, String>,
    chatPrefs: ChatPrefs,
    maxBytes: Int,
    maxNameChars: Int,
    marks: MarkController,
    access: RoomAccess,
    mentionMembers: List<MentionCandidate>,
    roomRefs: List<RoomCandidate>,
    onAuthorClick: (AccountId) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    onNotice: (String) -> Unit,
    /** Shows a message of the room's main chat, which a reply in the thread quoted. */
    onOpenInChat: (MessageId) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DisposableEffect(controller) { onDispose { controller.closeThread() } }
    val ui by controller.state.collectAsState()
    val open = ui.open
    if (open == null) {
        SidePanelFrame(stringResource(Res.string.threads_panel_title), onClose, modifier) {
            ThreadList(ui.threads, names, chatPrefs.timestamps24h, onOpen = { controller.openThread(it, null) })
        }
    } else {
        ThreadView(
            open, controller, quotes, names, availability, localId, roomNames, chatPrefs, maxBytes, maxNameChars,
            marks,
            access,
            mentionMembers,
            roomRefs,
            onAuthorClick,
            onRoomRef,
            onError,
            onNotice,
            onOpenInChat,
            onClose,
            modifier,
        )
    }
}

@Composable
private fun ThreadList(
    threads: List<ThreadListEntry>,
    names: Map<AccountId, String>,
    use24h: Boolean,
    onOpen: (MessageId) -> Unit,
) {
    if (threads.isEmpty()) {
        EmptyState(
            FontAwesomeIcons.Solid.Comments,
            stringResource(Res.string.threads_empty_headline),
            stringResource(Res.string.threads_empty_body),
        )
        return
    }
    LazyColumn(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items(threads, key = { it.summary.rootId.value.toString() }) { entry ->
            ThreadRow(entry, names, use24h, onClick = { onOpen(entry.summary.rootId) })
        }
    }
}

@Composable
private fun ThreadRow(entry: ThreadListEntry, names: Map<AccountId, String>, use24h: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val root = entry.root
    val unknown = stringResource(Res.string.room_unknown_user)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (root != null) {
            YapAvatar(root.accountId, names[root.accountId] ?: unknown, size = 36.dp)
        } else {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(colors.bgSurface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    FontAwesomeIcons.Solid.Comments, null, Modifier.size(16.dp), tint = colors.textMuted,
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            BasicText(
                threadTitle(entry.summary.name, root),
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    pluralStringResource(
                        Res.plurals.threads_message_count,
                        entry.summary.replyCount,
                        entry.summary.replyCount
                    ),
                    style = yapType.bodyXs.copy(color = colors.textSubtle),
                    maxLines = 1,
                )
                BasicText(
                    " · " + groupStampText(entry.summary.lastActivity, use24h),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The thread's name, else the first line of the message that started it. */
@Composable
internal fun threadTitle(name: String?, root: MessageDisplayItem?): String {
    val references = LocalReferenceNames.current
    val excerpt = (root as? MessageDisplayItem.Text)?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }
        ?.let { DiscordMarkdownTransformer.stripToPlain(it, references) }
        ?.takeIf { it.isNotBlank() }
    return name?.takeIf { it.isNotBlank() }?.let(references::resolve) ?: excerpt
    ?: stringResource(Res.string.threads_unnamed)
}

@Composable
private fun ThreadView(
    open: OpenThreadState,
    controller: ThreadsController,
    quotes: QuoteCache,
    names: Map<AccountId, String>,
    availability: Map<AccountId, AvailabilityLabel>,
    localId: AccountId?,
    roomNames: Map<RoomId, String>,
    chatPrefs: ChatPrefs,
    maxBytes: Int,
    maxNameChars: Int,
    marks: MarkController,
    access: RoomAccess,
    mentionMembers: List<MentionCandidate>,
    roomRefs: List<RoomCandidate>,
    onAuthorClick: (AccountId) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    onNotice: (String) -> Unit,
    onOpenInChat: (MessageId) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val colors = yapColors
    val listState = rememberLazyListState()
    var composer by remember(open.rootId) { mutableStateOf("") }
    var replyTarget by remember(open.rootId) { mutableStateOf<ReplyTarget?>(null) }
    val title = threadTitle(open.name ?: (open.root as? MessageDisplayItem.Text)?.threadName, open.root)
    val atPresent = !open.hasMoreNewer
    val rows = remember(open.items) { groupItems(open.items) }
    val rootGroup = remember(open.root) { open.root?.let { ChatGroup(it.accountId, listOf(it)) } }
    val rowHeights = remember(open.rootId) { RowHeights() }

    // Keyed on the end of the list: a page of older replies prepended by loadOlder must not pull the view down.
    LaunchedEffect(open.rootId, open.items.lastOrNull()?.messageId, atPresent) {
        // New replies keep the view at the newest one, unless a jump is under way or the newest are not loaded.
        if (atPresent && open.scrollTarget == null) {
            runGuarded { listState.scrollToItem(maxOf(0, listState.layoutInfo.totalItemsCount - 1)) }
        }
    }
    // The thread's window loads its page at once, so the target is in the first rows that arrive; when it
    // is not, the window could not open around it and shows the latest replies instead.
    LaunchedEffect(open.scrollTarget, rows) {
        val target = open.scrollTarget ?: return@LaunchedEffect
        // The root header is list row 0, the replies follow it.
        val row = when {
            target == open.rootId -> 0
            rows.isEmpty() -> return@LaunchedEffect
            else -> rows.indexOfFirst { group -> group.items.any { it.messageId == target } }
                .let { if (it >= 0) it + 1 else rows.size }
        }
        runGuarded { listState.scrollToItem(row) }
        controller.scrolled()
    }
    LaunchedEffect(listState, open.rootId) {
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index,
                listState.layoutInfo.totalItemsCount,
            )
        }.collectLatest { (first, last, total) ->
            if (first < LOAD_MORE_THRESHOLD) controller.loadOlder()
            if (last != null && last >= total - LOAD_MORE_THRESHOLD) controller.loadNewer()
        }
    }

    val quoteOf = rememberQuoteOf(quotes, listOfNotNull(open.root) + open.items)
    val context = remember(
        names, availability, localId, roomNames, chatPrefs.timestamps24h, quoteOf, open.highlighted, marks, access,
    ) {
        MessageContext(
            names, availability, localId, roomNames, chatPrefs.timestamps24h, quoteOf,
            surface = MessageSurface.Thread, flashed = open.highlighted, marks = marks, access = access,
        )
    }
    val callbacks = remember(open.rootId, controller, onAuthorClick, onRoomRef, onError, onNotice, onOpenInChat) {
        MessageCallbacks(
            onAuthorClick = onAuthorClick,
            onRoomRef = onRoomRef,
            onError = onError,
            onNotice = onNotice,
            // A reply here quotes a message of this thread, of the main chat, or of another thread.
            onOpen = { item ->
                when (val root = item.threadRoot) {
                    open.rootId -> controller.jumpTo(item.messageId)
                    null -> onOpenInChat(item.messageId)
                    else -> controller.openThread(root, null, item.messageId)
                }
            },
            onReply = { replyTarget = it },
        )
    }

    MessagePane(
        rows = rows,
        context = context,
        callbacks = callbacks,
        listState = listState,
        rowHeights = rowHeights,
        showJumpToPresent = !atPresent,
        onJumpToPresent = controller::jumpToPresent,
        header = {
            Row(
                Modifier.fillMaxWidth().height(49.dp).padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                YapIconButton(
                    FontAwesomeIcons.Solid.ArrowLeft,
                    stringResource(Res.string.desc_back),
                    controller::closeThread,
                )
                BasicText(
                    title,
                    style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                YapIconButton(FontAwesomeIcons.Solid.Times, stringResource(Res.string.desc_close_panel), onClose)
            }
        },
        listHeader = {
            item(key = "root") {
                Column {
                    if (rootGroup != null) {
                        MessageGroup(rootGroup, context, callbacks)
                    } else {
                        BasicText(
                            stringResource(Res.string.threads_root_unavailable),
                            style = yapType.bodySm.copy(color = colors.textMuted),
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp).height(1.dp).background(colors.borderNormal))
                    if (open.items.isEmpty() && !open.openFailed) {
                        BasicText(
                            stringResource(Res.string.threads_no_replies),
                            style = yapType.bodySm.copy(color = colors.textMuted),
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                }
            }
        },
        bottom = {
            if (open.naming && access.canWrite) {
                YapTextField(
                    value = open.name.orEmpty(),
                    onValueChange = { controller.setName(it.take(maxNameChars)) },
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    placeholder = stringResource(Res.string.threads_name_placeholder),
                )
            }
            if (access.canWrite) {
                ChatComposer(
                    value = composer,
                    onValueChange = { composer = it },
                    title = stringResource(Res.string.threads_composer_title),
                    maxBytes = maxBytes,
                    showCharCount = chatPrefs.showCharCount,
                    sendWithEnter = chatPrefs.sendWithEnter,
                    onSend = {
                        val sent = composer
                        controller.send(sent, maxBytes, replyTarget?.messageId) {
                            if (composer == sent) composer = ""
                            replyTarget = null
                        }
                    },
                    reply = replyTarget,
                    onCancelReply = { replyTarget = null },
                    onAttach = {},
                    members = mentionMembers,
                    rooms = roomRefs,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 8.dp),
                )
            } else {
                ReadOnlyNotice(
                    archived = access.archived,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 8.dp),
                )
            }
        },
        modifier = modifier.fillMaxSize(),
    )
}
