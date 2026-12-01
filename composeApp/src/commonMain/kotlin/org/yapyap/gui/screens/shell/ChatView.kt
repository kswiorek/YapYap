package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.files.AttachTray
import org.yapyap.gui.files.OutgoingRow
import org.yapyap.gui.files.OutgoingSendRow
import org.yapyap.gui.files.rememberFileActions
import org.yapyap.gui.media.Lightbox
import org.yapyap.gui.media.LightboxMedia
import org.yapyap.gui.media.LocalOpenLightbox
import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.gui.platform.fileDropTarget
import org.yapyap.gui.prefs.ChatPrefs
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.ChatController
import org.yapyap.gui.state.PendingState
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_date
import yapyap.composeapp.generated.resources.chat_date_at
import yapyap.composeapp.generated.resources.chat_dismiss
import yapyap.composeapp.generated.resources.chat_empty_body
import yapyap.composeapp.generated.resources.chat_jump_to_present
import yapyap.composeapp.generated.resources.chat_not_sent
import yapyap.composeapp.generated.resources.chat_retry
import yapyap.composeapp.generated.resources.chat_sending
import yapyap.composeapp.generated.resources.chat_today_at
import yapyap.composeapp.generated.resources.chat_typing_many
import yapyap.composeapp.generated.resources.chat_typing_one
import yapyap.composeapp.generated.resources.chat_typing_two
import yapyap.composeapp.generated.resources.chat_yesterday_at
import yapyap.composeapp.generated.resources.drop_to_attach
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import kotlin.time.Instant

@Composable
fun ChatView(
    runtime: OrchestratorRuntime,
    roomId: RoomId,
    title: String,
    localId: AccountId?,
    names: Map<AccountId, String>,
    availability: Map<AccountId, AvailabilityLabel>,
    maxBytes: Int,
    keepCopyMaxBytes: Long,
    onError: (String) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    onOpenMembers: () -> Unit,
    onLeave: () -> Unit,
    onCloseView: () -> Unit,
    onMarkRead: () -> Unit,
    persistDraft: (String) -> Unit,
    initialDraft: String,
    modifier: Modifier = Modifier,
    chatPrefs: ChatPrefs = ChatPrefs(),
    onAuthorClick: (AccountId) -> Unit = {},
    trailingOverlay: @Composable BoxScope.() -> Unit = {},
) {
    val colors = yapColors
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
        )
    }
    DisposableEffect(controller) {
        controller.start()
        onDispose { controller.dispose() }
    }
    val ui by controller.state.collectAsState()

    var composer by remember(roomId) { mutableStateOf(initialDraft) }
    val listState = rememberLazyListState()
    val rowHeights = remember(roomId) { RowHeights() }
    var pinnedToBottom by remember(roomId) { mutableStateOf(true) }

    suspend fun scrollToEnd() {
        runGuarded { listState.scrollToItem(maxOf(0, listState.layoutInfo.totalItemsCount - 1)) }
    }

    LaunchedEffect(ui.items.size, ui.pending.size, ui.sends.size) {
        if (pinnedToBottom && (ui.items.isNotEmpty() || ui.pending.isNotEmpty() || ui.sends.isNotEmpty())) {
            scrollToEnd()
        }
        onMarkRead()
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.layoutInfo.totalItemsCount }
            .collectLatest { (first, total) ->
                pinnedToBottom = first + listState.layoutInfo.visibleItemsInfo.size >= total - 1
                if (first < 3) controller.loadOlder()
            }
    }
    // The prefs controller debounces the writes.
    LaunchedEffect(composer) {
        persistDraft(composer)
    }

    val rows = remember(ui.items) { groupItems(ui.items) }

    var lightbox by remember(roomId) { mutableStateOf<LightboxMedia?>(null) }
    var dropHovered by remember(roomId) { mutableStateOf(false) }
    val fileActions = rememberFileActions(onError)

    Box(
        modifier.fillMaxSize().background(colors.bgChat)
            .fileDropTarget(onHover = { dropHovered = it }, onDrop = { controller.attach(it, keepCopyMaxBytes) }),
    ) {
        CompositionLocalProvider(LocalOpenLightbox provides { lightbox = it }) {
            Column(Modifier.fillMaxSize()) {
                ChatHeader(title, onOpenMembers, onLeave, onCloseView)
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))

                // The narrow-window member overlay renders here (trailingOverlay), not at
                // the shell root: this Box ends exactly where the input box begins, so the
                // panel's bottom edge always clears the composer with no measurement.
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (rows.isEmpty() && ui.pending.isEmpty() && ui.sends.isEmpty()) {
                        EmptyRoom(title)
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        ) {
                            items(rows, key = { it.key }) { row ->
                                // Rows load media on their own; a row scrolled back in keeps its height meanwhile.
                                Box(Modifier.holdRowHeight(row.key, rowHeights)) {
                                    MessageGroup(
                                        row = row,
                                        names = names,
                                        availability = availability,
                                        localId = localId,
                                        timestamps24h = chatPrefs.timestamps24h,
                                        onAuthorClick = onAuthorClick,
                                        onRoomRef = onRoomRef,
                                        onError = onError,
                                    )
                                }
                            }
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
                                            stringResource(Res.string.chat_retry) to
                                                    { controller.retryPending(p.localKey, maxBytes) },
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    if (!pinnedToBottom) {
                        Box(
                            Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.brand)
                                .clickable {
                                    pinnedToBottom = true
                                    scope.launch { scrollToEnd() }
                                }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                        ) {
                            BasicText(
                                stringResource(Res.string.chat_jump_to_present),
                                style = yapType.bodyXs.copy(color = colors.textStrong),
                            )
                        }
                    }
                    trailingOverlay()
                }

                ui.openError?.let { ErrorLine(it) }
                ui.sendError?.let { ErrorLine(it, onDismiss = controller::dismissSendError) }
                TypingIndicator(ui.typingNames)
                if (ui.tray.isNotEmpty()) {
                    AttachTray(
                        ui.tray,
                        onKeepCopyChange = controller::setKeepCopy,
                        onRemove = controller::removeAttached,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                ChatComposer(
                    value = composer,
                    onValueChange = {
                        composer = it
                        controller.onComposerTyped()
                    },
                    title = title,
                    maxBytes = maxBytes,
                    showCharCount = chatPrefs.showCharCount,
                    sendWithEnter = chatPrefs.sendWithEnter,
                    onSend = {
                        val sent = composer
                        controller.send(sent, maxBytes) { if (composer == sent) composer = "" }
                    },
                    onAttach = { controller.attachFromPicker(keepCopyMaxBytes) },
                    modifier = Modifier.fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 4.dp),
                )
            }
        }
        lightbox?.let { Lightbox(it, fileActions, onClose = { lightbox = null }) }
        if (dropHovered) DropOverlay()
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
            BasicText(
                stringResource(Res.string.chat_dismiss),
                style = yapType.bodyXs.copy(color = colors.textSubtle),
                modifier = Modifier.clickable { onDismiss() }.padding(4.dp),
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
private fun MessageGroup(
    row: ChatGroup,
    names: Map<AccountId, String>,
    availability: Map<AccountId, AvailabilityLabel>,
    localId: AccountId?,
    timestamps24h: Boolean,
    onAuthorClick: (AccountId) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
) {
    val colors = yapColors
    val first = row.items.first()
    if (first is MessageDisplayItem.Gap) {
        GapDivider()
        return
    }
    val name = names[first.accountId] ?: stringResource(Res.string.room_unknown_user)
    val stamp = groupStampText(first.timestamp, timestamps24h)
    val mentionedMe = localId != null && row.items.any {
        it is MessageDisplayItem.Text && MentionMatcher.mentionsMe(it.text, localId)
    }
    // Whole-row hover highlight (Discord-style); mention tint underneath.
    val rowInteraction = remember { MutableInteractionSource() }
    val rowHovered by rowInteraction.collectIsHoveredAsState()
    val bg = when {
        rowHovered -> colors.modHover
        mentionedMe -> colors.mentionRowBg
        else -> Color.Transparent
    }
    val nameInteraction = remember { MutableInteractionSource() }
    val nameHovered by nameInteraction.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().background(bg).padding(vertical = 8.dp)
            .hoverable(rowInteraction),
    ) {
        Box(Modifier.width(56.dp), contentAlignment = Alignment.TopCenter) {
            val online = availability[first.accountId]?.let { it == AvailabilityLabel.ONLINE }
            Box {
                Avatar(first.accountId, name, size = 40.dp)
                StatusDot(online, Modifier.align(Alignment.BottomEnd).size(12.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            // Name + stamp share a flow row: adjacent with padding, and the stamp
            // drops underneath instead of crushing the name on narrow windows.
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    name,
                    style = yapType.bodyMdMedium.copy(
                        color = if (names[first.accountId] == null) colors.textMuted else colors.textStrong,
                        textDecoration = if (nameHovered) TextDecoration.Underline else null,
                    ),
                    modifier = Modifier.clickable(
                        interactionSource = nameInteraction,
                        indication = null,
                    ) { onAuthorClick(first.accountId) },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    stamp,
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                )
            }
            row.items.forEach { item ->
                MessageBody(item, names, onRoomRef, onError, Modifier.padding(top = 2.dp, end = 24.dp))
            }
        }
    }
}

/** Full Discord-style group stamp ("Today at 21:07"), localized via resources. */
@Composable
private fun groupStampText(t: Instant, use24h: Boolean): String {
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val time = remember(t, use24h, am, pm) { formatTime(t, use24h, am, pm) }
    return when (dayOffset(t)) {
        0 -> stringResource(Res.string.chat_today_at, time)
        1 -> stringResource(Res.string.chat_yesterday_at, time)
        else -> {
            val local = t.toLocalDateTime(TimeZone.currentSystemDefault())
            val date = stringResource(
                Res.string.chat_date,
                local.day,
                stringResource(monthRes(local.month)),
                local.year,
            )
            stringResource(Res.string.chat_date_at, date, time)
        }
    }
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
