package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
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
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.prefs.ChatPrefs
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.OpenThreadState
import org.yapyap.gui.state.ThreadListEntry
import org.yapyap.gui.state.ThreadsController
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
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

/** How close to the first row the list scrolls before the thread loads older messages. */
private const val LOAD_OLDER_THRESHOLD = 3

/**
 * W27: the room's threads, or one open thread with its composer. The open thread's window closes when
 * the panel leaves composition, so switching to another panel never leaves it registered.
 */
@Composable
fun ThreadsPanel(
    controller: ThreadsController,
    names: Map<AccountId, String>,
    roomNames: Map<RoomId, String>,
    chatPrefs: ChatPrefs,
    maxBytes: Int,
    maxNameChars: Int,
    mentionMembers: List<MentionCandidate>,
    roomRefs: List<RoomCandidate>,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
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
            open, controller, names, roomNames, chatPrefs, maxBytes, maxNameChars, mentionMembers, roomRefs,
            onRoomRef, onError, onClose, modifier,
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
            Avatar(root.accountId, names[root.accountId] ?: unknown, size = 36.dp)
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
private fun threadTitle(name: String?, root: MessageDisplayItem?): String {
    val excerpt = (root as? MessageDisplayItem.Text)?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
    return name?.takeIf { it.isNotBlank() } ?: excerpt ?: stringResource(Res.string.threads_unnamed)
}

@Composable
private fun ThreadView(
    open: OpenThreadState,
    controller: ThreadsController,
    names: Map<AccountId, String>,
    roomNames: Map<RoomId, String>,
    chatPrefs: ChatPrefs,
    maxBytes: Int,
    maxNameChars: Int,
    mentionMembers: List<MentionCandidate>,
    roomRefs: List<RoomCandidate>,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val colors = yapColors
    val listState = rememberLazyListState()
    var composer by remember(open.rootId) { mutableStateOf("") }
    val title = threadTitle(open.name ?: (open.root as? MessageDisplayItem.Text)?.threadName, open.root)

    LaunchedEffect(open.rootId, open.items.size) {
        // New replies keep the view at the newest one; the root header is row 0.
        runGuarded { listState.scrollToItem(maxOf(0, listState.layoutInfo.totalItemsCount - 1)) }
    }
    LaunchedEffect(listState, open.rootId) {
        snapshotFlow { listState.firstVisibleItemIndex }.collectLatest { if (it < LOAD_OLDER_THRESHOLD) controller.loadOlder() }
    }

    Column(modifier.background(colors.bgApp).fillMaxHeight().width(SIDE_PANEL_WIDTH)) {
        Row(
            Modifier.fillMaxWidth().height(49.dp).padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            YapIconButton(
                FontAwesomeIcons.Solid.ArrowLeft,
                stringResource(Res.string.desc_back),
                controller::closeThread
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
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        LazyColumn(Modifier.weight(1f).fillMaxWidth().background(colors.bgChat), state = listState) {
            item(key = "root") {
                Column {
                    ThreadMessage(open.root, names, roomNames, chatPrefs.timestamps24h, onRoomRef, onError)
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(colors.borderNormal)
                    )
                    if (open.items.isEmpty() && !open.openFailed) {
                        BasicText(
                            stringResource(Res.string.threads_no_replies),
                            style = yapType.bodySm.copy(color = colors.textMuted),
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
            items(open.items, key = { it.messageId.value.toString() }) {
                ThreadMessage(it, names, roomNames, chatPrefs.timestamps24h, onRoomRef, onError)
            }
        }
        if (open.naming) {
            YapTextField(
                value = open.name.orEmpty(),
                onValueChange = { controller.setName(it.take(maxNameChars)) },
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
                placeholder = stringResource(Res.string.threads_name_placeholder),
            )
        }
        ChatComposer(
            value = composer,
            onValueChange = { composer = it },
            title = stringResource(Res.string.threads_composer_title),
            maxBytes = maxBytes,
            showCharCount = chatPrefs.showCharCount,
            sendWithEnter = chatPrefs.sendWithEnter,
            onSend = {
                val sent = composer
                controller.send(sent, maxBytes) { if (composer == sent) composer = "" }
            },
            onAttach = {},
            members = mentionMembers,
            rooms = roomRefs,
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        )
    }
}

/** One message of the thread (or its root): avatar, name, time and body; [item] null is a root that is not available. */
@Composable
private fun ThreadMessage(
    item: MessageDisplayItem?,
    names: Map<AccountId, String>,
    roomNames: Map<RoomId, String>,
    use24h: Boolean,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
) {
    val colors = yapColors
    if (item == null) {
        BasicText(
            stringResource(Res.string.threads_root_unavailable),
            style = yapType.bodySm.copy(color = colors.textMuted),
            modifier = Modifier.padding(16.dp),
        )
        return
    }
    val name = names[item.accountId] ?: stringResource(Res.string.room_unknown_user)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Avatar(item.accountId, name, size = 32.dp)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    name,
                    style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                BasicText(
                    groupStampText(item.timestamp, use24h),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                )
            }
            SelectionContainer {
                MessageBody(item, names, onRoomRef, onError, Modifier.padding(top = 2.dp), roomNames)
            }
        }
    }
}
