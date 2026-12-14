package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.SheetContent
import org.yapyap.gui.components.StubPage
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapBottomSheet
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.embeds.EmbedPreviews
import org.yapyap.gui.embeds.LocalEmbedPreviews
import org.yapyap.gui.embeds.embedHttpClient
import org.yapyap.gui.files.FilesController
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.files.rememberFileActions
import org.yapyap.gui.media.Lightbox
import org.yapyap.gui.media.LightboxMedia
import org.yapyap.gui.media.LocalOpenLightbox
import org.yapyap.gui.media.LocalStreamWindows
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.yapImageLoader
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.gui.platform.LocalPushToTalkHook
import org.yapyap.gui.platform.askCallPermissions
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.screens.setup.Base64Encoder
import org.yapyap.gui.screens.setup.NewcomerStatusBanner
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.session.IncomingShare
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.CallController
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.state.QuoteCache
import org.yapyap.gui.state.ReadStateStore
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomMembersController
import org.yapyap.gui.state.RoomsController
import org.yapyap.gui.state.SearchController
import org.yapyap.gui.state.TaskbarBadgeController
import org.yapyap.gui.state.ThreadsController
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.DirectLinkStatus
import org.yapyap.orchestrator.LocalTransportStatus
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.call.SourceKind
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_share_of
import yapyap.composeapp.generated.resources.chat_message_unavailable
import yapyap.composeapp.generated.resources.mention_unknown_room
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.stub_friends_body
import yapyap.composeapp.generated.resources.stub_friends_headline
import yapyap.composeapp.generated.resources.stub_friends_title
import yapyap.composeapp.generated.resources.toast_invite_copied
import yapyap.composeapp.generated.resources.toast_onboarding_cancel_failed
import yapyap.composeapp.generated.resources.toast_onboarding_cancelled
import yapyap.composeapp.generated.resources.toast_room_copied
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private val ROOM_PANE_WIDTH = 300.dp
private val RAIL_WIDTH = 72.dp

/** The chat keeps at least this much room beside a docked side panel the user widens. */
private val CHAT_MIN_WIDTH = 400.dp
private const val RECENT_ROOMS_SHOWN = 3

/** The running app: provides the shell-wide file state and image loader, then draws the shell. */
@Composable
fun MainShell(
    session: YapSession,
    runtime: OrchestratorRuntime,
    transportStatus: LocalTransportStatus,
    directLinkStatus: DirectLinkStatus,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val filesController = remember(runtime) {
        FilesController(scope, runtime.files) { session.showToast(it, ToastKind.Error) }
    }
    LaunchedEffect(filesController) { filesController.start() }
    val http = remember { embedHttpClient() }
    DisposableEffect(http) { onDispose { http.close() } }
    val cacheMaxBytes = session.prefsController.prefs.collectAsState().value.embeds.cacheMaxBytes
    val context = LocalPlatformContext.current
    val imageLoader = remember(cacheMaxBytes) {
        yapImageLoader(context, http, Path(session.dataDirectory, "gui-cache", "images"), cacheMaxBytes)
    }
    DisposableEffect(imageLoader) { onDispose { imageLoader.shutdown() } }
    val embedPreviews = remember(http) { EmbedPreviews(http, Path(session.dataDirectory, "gui-cache")) }
    LaunchedEffect(embedPreviews) {
        val retention = session.prefsController.prefs.value.embeds.cacheRetentionDays.days
        imageLoader.diskCache?.let { embedPreviews.sweep(retention, it) }
    }
    // One lightbox for the whole shell: media opens over the window from the chat, a thread or a search result.
    var lightbox by remember { mutableStateOf<LightboxMedia?>(null) }
    val openLightbox: (LightboxMedia) -> Unit = remember { { lightbox = it } }
    // One sheet, likewise: a message's actions on touch, the emoji picker and the chat header's overflow on Compact.
    var sheet by remember { mutableStateOf<SheetContent?>(null) }
    val focusManager = LocalFocusManager.current
    val openSheet: (SheetContent) -> Unit = remember(focusManager) {
        { content ->
            if (touchInput()) focusManager.clearFocus()
            sheet = content
        }
    }
    val fileActions = rememberFileActions { session.showToast(it, ToastKind.Error) }
    CompositionLocalProvider(
        LocalFilesController provides filesController,
        LocalYapImageLoader provides imageLoader,
        LocalEmbedPreviews provides embedPreviews,
        LocalUiPreferences provides session.prefsController,
        LocalOpenLightbox provides openLightbox,
        LocalOpenSheet provides openSheet,
    ) {
        Box(modifier.fillMaxSize()) {
            ShellContent(session, runtime, transportStatus, directLinkStatus, Modifier.fillMaxSize())
            lightbox?.let { Lightbox(it, fileActions, onClose = { lightbox = null }) }
            sheet?.let { content -> YapBottomSheet(onDismiss = { sheet = null }) { content(this) { sheet = null } } }
        }
    }
}

@Composable
private fun ShellContent(
    session: YapSession,
    runtime: OrchestratorRuntime,
    transportStatus: LocalTransportStatus,
    directLinkStatus: DirectLinkStatus,
    modifier: Modifier,
) {
    val colors = yapColors
    val scope = rememberCoroutineScope()
    val prefs by session.prefsController.prefs.collectAsState()
    val roomsController = remember(runtime) { RoomsController(scope, runtime, session.prefsController) }
    LaunchedEffect(roomsController) { roomsController.start() }
    val taskbarBadge = remember(runtime) { TaskbarBadgeController(scope, roomsController.items, session.taskbarBadge) }
    LaunchedEffect(taskbarBadge) { taskbarBadge.start() }
    val members = remember(runtime) {
        RoomMembersController(scope, runtime) { text, kind -> session.showToast(text, kind) }
    }
    val store = remember(session) { ReadStateStore(session) }
    val voice = LocalCapabilities.current.voice
    val videoCalls = LocalCapabilities.current.video
    val screenShare = LocalCapabilities.current.screenShare
    val calls = remember(runtime) {
        CallController(scope, runtime.calls, runtime.media, session.prefsController, askPermissions = ::askCallPermissions) {
            session.showToast(it, ToastKind.Error)
        }
    }
    LaunchedEffect(calls) { calls.start() }
    // A phone's output beside the call controls; it lists the outputs only while a call shows it.
    val outputControl: @Composable (Dp) -> Unit = { size ->
        val devices by runtime.media.devices.collectAsState()
        AudioOutputControl(devices, prefs.voice.outputDevice, calls::setOutputDevice, size)
    }
    val callVideos =
        remember(calls) { CallVideos(calls::showVideo, calls::showCameras) }
    val callScreens = remember(calls) {
        CallScreens(
            calls::listScreens,
            calls::listAudioApps,
            calls::shareOneApp,
            calls::savedStreamQuality,
            calls::hardwareEncoding,
            calls::shareScreen,
            calls::stopSharing,
            calls::watchStream,
            calls::stopWatchingStream,
        )
    }
    val liveCalls by calls.live.collectAsState()
    val currentCall by calls.current.collectAsState()
    // Push-to-talk hears the key anywhere on the desktop through the platform's hook, only while in a call with
    // push-to-talk on (the hook sees the keyboard outside this window). Without the hook it hears keys in this window
    // only, and a key released elsewhere never comes back up here.
    val pushToTalkHook = LocalPushToTalkHook.current
    val pushToTalkOn by calls.pushToTalk.collectAsState()
    val pushToTalkKey = prefs.voice.pushToTalkKey
    var hookHeard by remember { mutableStateOf(false) }
    LaunchedEffect(pushToTalkHook, pushToTalkOn, pushToTalkKey, currentCall != null) {
        hookHeard = false
        if (pushToTalkHook == null || !pushToTalkOn || pushToTalkKey == null || currentCall == null) return@LaunchedEffect
        try {
            pushToTalkHook.presses(pushToTalkKey).collect { held ->
                hookHeard = true
                calls.setPushToTalkHeld(held)
            }
        } finally {
            hookHeard = false
        }
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused, hookHeard) { if (!windowFocused && !hookHeard) calls.setPushToTalkHeld(false) }
    val speaking by calls.speaking.collectAsState()
    val mutedForMe by calls.mutedUsers.collectAsState()
    val userVolumes by calls.userVolumes.collectAsState()
    val streamVolumes by calls.streamVolumes.collectAsState()
    val focused by calls.focused.collectAsState()
    val fullView by calls.fullView.collectAsState()
    val poppedOut by calls.poppedOut.collectAsState()
    val mediaStalled by calls.mediaStalled.collectAsState()
    val windows = LocalStreamWindows.current
    val ringing by calls.ringing.collectAsState()
    val items by roomsController.items.collectAsState()
    val accounts by runtime.identity.accounts.collectAsState(initial = emptyList())
    val local by runtime.identity.localAccount.collectAsState(initial = null)
    val localId = local?.accountId
    val names = remember(accounts) { accounts.associate { it.accountId to it.displayName } }
    val availability = remember(accounts) { accounts.associate { it.accountId to it.availability.label } }
    val accountMap = remember(accounts) { accounts.associateBy { it.accountId } }

    val unknownUser = stringResource(Res.string.room_unknown_user)
    val roomRefs = remember(items) { items.map { RoomCandidate(it.details.roomId, it.title) } }
    var selectedId by remember { mutableStateOf<RoomId?>(null) }
    val selectedItem = remember(items, selectedId) { items.firstOrNull { it.details.roomId == selectedId } }
    val selected = selectedItem?.details?.roomId
    val mentionMembers = remember(selectedItem, names, unknownUser) {
        selectedItem?.details?.members.orEmpty().filter { it.status == RoomMemberStatus.ACTIVE }
            .map { MentionCandidate(it.accountId, names[it.accountId] ?: unknownUser) }
    }
    val roomNames = remember(roomRefs) { roomRefs.associate { it.roomId to it.name } }
    val unknownRoom = stringResource(Res.string.mention_unknown_room)
    val referenceNames = remember(names, roomNames, unknownUser, unknownRoom) {
        ReferenceNames(names, roomNames, unknownUser, unknownRoom)
    }
    val threadsController = remember(selected) {
        selected?.let { room ->
            ThreadsController(scope, runtime.messaging, room) {
                session.showToast(
                    it,
                    ToastKind.Error
                )
            }
        }
    }
    DisposableEffect(threadsController) {
        threadsController?.start()
        onDispose { threadsController?.dispose() }
    }
    val quotes = remember(runtime) { QuoteCache(scope, runtime.messaging) }
    val searchController = remember(runtime) {
        SearchController(scope, runtime.messaging) { session.showToast(it, ToastKind.Error) }
    }
    LaunchedEffect(searchController, selected) { searchController.setRoom(selected) }
    var destination by remember { mutableStateOf(RailDestination.Home) }
    var dialog by remember { mutableStateOf<ShellDialog?>(null) }
    val widthClass = LocalWidthClass.current
    val compact = widthClass == WidthClass.Compact
    // Compact and Medium show one pane at a time: the chat stacks over the room list, and back returns to it.
    val stacked = compact || widthClass == WidthClass.Medium
    val docked = widthClass == WidthClass.Wide
    // The drawer and the account sheet belong to the Compact shell; a wider window closes them.
    var drawerOpen by remember { mutableStateOf(false) }
    var youOpen by remember { mutableStateOf(false) }
    LaunchedEffect(compact) {
        drawerOpen = false
        youOpen = false
    }
    // A room asked for from outside the shell (a tapped notification) opens like a room-list click.
    val roomToOpen by session.roomToOpen.collectAsState()
    LaunchedEffect(roomToOpen) {
        val roomId = roomToOpen ?: return@LaunchedEffect
        selectedId = roomId
        destination = RailDestination.Home
        session.roomOpened()
    }
    // A call answered from its notification joins like the ringing dialog's Accept.
    val callToAnswer by session.callToAnswer.collectAsState()
    LaunchedEffect(callToAnswer) {
        val roomId = callToAnswer ?: return@LaunchedEffect
        calls.join(roomId)
        selectedId = roomId
        destination = RailDestination.Home
        session.callAnswered()
    }
    // Content shared from another app asks which room it goes to; that room's chat then takes it.
    val incomingShare by session.incomingShare.collectAsState()
    LaunchedEffect(incomingShare) { if (incomingShare != null) dialog = ShellDialog.ShareTo }
    var shareFor by remember { mutableStateOf<Pair<RoomId, IncomingShare>?>(null) }
    // Side panel visibility: a manual toggle wins, but it resets whenever the window enters or leaves
    // Wide (shrinking hides the panel, growing shows it docked).
    var rightOverride by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(docked) { rightOverride = null }
    // A stacked chat opens without its panel, which would cover it on a Compact window.
    LaunchedEffect(selected) { if (stacked) rightOverride = null }
    val showRight = rightOverride ?: docked
    // A username click in chat opens that account's profile in the panel.
    var profileId by remember(selected) { mutableStateOf<AccountId?>(null) }
    var panel by remember(selected) { mutableStateOf(SidePanelKind.Members) }
    var jump by remember(selected) { mutableStateOf<MessageJump?>(null) }
    val closePanel = {
        rightOverride = false
        profileId = null
    }

    // A header button opens its panel, or closes it when it is already the one showing.
    fun togglePanel(kind: SidePanelKind) {
        if (showRight && panel == kind && (kind != SidePanelKind.Members || profileId == null)) {
            closePanel()
        } else {
            panel = kind
            profileId = null
            rightOverride = true
        }
    }
    // A message to show waits here until its room is the selected one, then opens in its chat or thread.
    var pendingOpen by remember { mutableStateOf<MessageToOpen?>(null) }
    LaunchedEffect(pendingOpen, selected, threadsController) {
        val open = pendingOpen ?: return@LaunchedEffect
        if (open.roomId != selected || threadsController == null) return@LaunchedEffect
        val root = open.item.threadRoot
        if (root == null) {
            jump = MessageJump(open.item.messageId)
            // The panel resets with the room; the panel the message was opened from stays in view next to it,
            // except on a Compact window, where it would cover the message.
            open.panel?.let {
                panel = it
                profileId = null
                rightOverride = !compact
            }
        } else {
            threadsController.openThread(root, null, anchor = open.item.messageId)
            panel = SidePanelKind.Threads
            profileId = null
            rightOverride = true
        }
        pendingOpen = null
    }
    fun openMessage(roomId: RoomId, item: MessageDisplayItem.Text, panel: SidePanelKind?) {
        pendingOpen = MessageToOpen(roomId, item, panel)
        if (roomId != selected) selectedId = roomId
        destination = RailDestination.Home
    }
    val unavailableMsg = stringResource(Res.string.chat_message_unavailable)
    var inboxOpen by remember { mutableStateOf(false) }

    LaunchedEffect(selected, selectedItem?.preview?.timestamp) {
        selected?.let { store.markRead(it, Clock.System.now().toEpochMilliseconds()) }
    }

    val newcomerState by runtime.onboarding.newcomerState.collectAsState()
    val cancelledMsg = stringResource(Res.string.toast_onboarding_cancelled)
    val cancelFailedMsg = stringResource(Res.string.toast_onboarding_cancel_failed)
    val roomCopiedMsg = stringResource(Res.string.toast_room_copied)
    val inviteCopiedMsg = stringResource(Res.string.toast_invite_copied)
    // Cancelling burns the one-time secret, so the dialog confirms first; only a completed cancel says so.
    val cancelOnboarding: () -> Unit = {
        scope.launch {
            runGuarded { runtime.onboarding.newcomerCancelOnboarding() }.fold(
                onSuccess = { session.showToast(cancelledMsg, ToastKind.Info) },
                onFailure = { session.showToast(cancelFailedMsg, ToastKind.Error) },
            )
        }
    }
    // The staged join invite (new-account / add-device paths) stays while onboarding is active so the
    // banner can reopen the overlay after Done; it is cleared once onboarding completes.
    val pendingInvite by session.pendingInviteBytes.collectAsState()
    var showInvite by remember { mutableStateOf(false) }
    LaunchedEffect(pendingInvite) {
        if (pendingInvite != null) showInvite = true
    }
    LaunchedEffect(newcomerState) {
        if (newcomerState == OnboardingState.COMPLETE || newcomerState == OnboardingState.IDLE) {
            if (pendingInvite != null) session.clearPendingInvite()
        }
    }

    val overlayOpen = dialog != null || showInvite || drawerOpen || youOpen
    val shellFocus = remember { FocusRequester() }
    LaunchedEffect(overlayOpen) { if (!overlayOpen) shellFocus.requestFocus() }
    fun openAdjacentRoom(step: Int) {
        adjacentRoom(items.map { it.details.roomId }, selected, step)?.let {
            selectedId = it
            destination = RailDestination.Home
        }
    }

    fun runShortcut(shortcut: ShellShortcut) {
        when (shortcut) {
            ShellShortcut.QuickSwitcher -> dialog = ShellDialog.QuickSwitcher
            ShellShortcut.NewRoom -> dialog = ShellDialog.CreateRoom
            ShellShortcut.Settings -> dialog = ShellDialog.Settings
            ShellShortcut.PreviousRoom -> openAdjacentRoom(-1)
            ShellShortcut.NextRoom -> openAdjacentRoom(1)
            ShellShortcut.MarkAllRead -> {
                val now = Clock.System.now().toEpochMilliseconds()
                items.forEach { store.markRead(it.details.roomId, now) }
            }
        }
    }

    // The room whose chat shows: beside the room list when Expanded or Wide, stacked over it otherwise.
    val chatItem = selectedItem?.takeIf { destination == RailDestination.Home }
    // Back walks the stacked shell outwards: the panel over the chat, the chat, the Compact inbox, then Friends.
    // Overlays and dialogs take it before the shell; wider windows leave it (Esc on the desktop) to them.
    val back: (() -> Unit)? = when {
        !stacked -> null
        chatItem != null && showRight -> closePanel
        chatItem != null -> ({ selectedId = null })
        compact && inboxOpen -> ({ inboxOpen = false })
        destination == RailDestination.Friends -> ({ destination = RailDestination.Home })
        else -> null
    }
    BackPressHandler(enabled = back != null) { back?.invoke() }

    // Expanded and Wide: the rail and room list have fixed widths and the chat takes the rest; the side panel is
    // docked when Wide and floats over the chat otherwise. Medium: the rail beside one pane, the room list or the
    // chat stacked over it, the panel floating. Compact: one pane between a top bar and a bottom navigation bar, the
    // rail in a drawer, the members and profiles in a sheet and the other panels over the chat. Overlays are siblings
    // below, so they never push the row.
    // Previews and input fields show references by name: the shell knows every account and room.
    CompositionLocalProvider(LocalReferenceNames provides referenceNames) {
        BoxWithConstraints(
            modifier.fillMaxSize().background(colors.bgApp)
                .onPreviewKeyEvent { event ->
                    // Never consumed: the key still types where it would.
                    if (!hookHeard && event.key.keyCode == prefs.voice.pushToTalkKey) {
                        when (event.type) {
                            KeyEventType.KeyDown -> calls.setPushToTalkHeld(true)
                            KeyEventType.KeyUp -> calls.setPushToTalkHeld(false)
                        }
                    }
                    val shortcut = event.shellShortcut()
                    if (shortcut == null || overlayOpen) {
                        false
                    } else {
                        runShortcut(shortcut)
                        true
                    }
                }
                .focusRequester(shellFocus)
                .focusable(),
        ) {
            val sidePanelWidth = prefs.appearance.sidePanelWidth.dp
            val dockedPanelMax = maxWidth - RAIL_WIDTH - ROOM_PANE_WIDTH - CHAT_MIN_WIDTH
            val overlaidPanelMax = maxWidth - RAIL_WIDTH

            val rightPanel: @Composable (RoomDetails, Modifier) -> Unit = { details, panelModifier ->
                when (panel) {
                    SidePanelKind.Members -> RightPanel(
                        details = details,
                        accounts = accountMap,
                        localId = localId,
                        onClose = closePanel,
                        focusAccountId = profileId,
                        onAddMembers = { dialog = ShellDialog.AddMembers(details.roomId) },
                        onManageMember = { dialog = ShellDialog.ManageMember(details.roomId, it) },
                        onCopyRoomId = {
                            copyToClipboard(details.roomId.value.toString())
                            session.showToast(roomCopiedMsg, ToastKind.Success)
                        },
                        modifier = panelModifier,
                    )

                    SidePanelKind.Search -> SearchPanel(
                        controller = searchController,
                        quotes = quotes,
                        names = names,
                        availability = availability,
                        localId = localId,
                        roomNames = roomNames,
                        timestamps24h = prefs.chat.timestamps24h,
                        onOpen = { hit -> openMessage(hit.roomId, hit.item, SidePanelKind.Search) },
                        onRoomRef = { room -> selectedId = room },
                        onError = { message -> session.showToast(message, ToastKind.Error) },
                        onClose = closePanel,
                        modifier = panelModifier,
                    )

                    SidePanelKind.Pinned -> PinnedPanel(onClose = closePanel, modifier = panelModifier)
                    SidePanelKind.Threads -> threadsController?.let {
                        ThreadsPanel(
                            controller = it,
                            quotes = quotes,
                            names = names,
                            availability = availability,
                            localId = localId,
                            roomNames = roomNames,
                            chatPrefs = prefs.chat,
                            maxBytes = runtime.messaging.maxTextMessageBytes,
                            maxNameChars = runtime.messaging.maxThreadNameChars,
                            mentionMembers = mentionMembers,
                            roomRefs = roomRefs,
                            onAuthorClick = { account ->
                                panel = SidePanelKind.Members; profileId = account; rightOverride = true
                            },
                            onRoomRef = { room -> selectedId = room },
                            onError = { message -> session.showToast(message, ToastKind.Error) },
                            onNotice = { message -> session.showToast(message, ToastKind.Info) },
                            // On a Compact window the panel covers the chat: it closes to show the message.
                            onOpenInChat = { id ->
                                jump = MessageJump(id)
                                if (compact) closePanel()
                            },
                            onClose = closePanel,
                            modifier = panelModifier,
                        )
                    }
                }
            }
            // The call this device is in, above the user panel (the bottom navigation bar when Compact).
            val callBar: (@Composable () -> Unit)? = currentCall?.takeIf { voice }?.let { call ->
                {
                    CallBar(
                        roomTitle = items.firstOrNull { it.details.roomId == call.roomId }?.title ?: "",
                        call = call,
                        onOpenRoom = { selectedId = call.roomId },
                        onMute = calls::toggleMute,
                        onDeafen = calls::toggleDeafen,
                        onCamera = if (videoCalls) calls::toggleCamera else null,
                        onLeave = calls::leave,
                        outputControl = outputControl,
                    )
                }
            }
            val roomList: @Composable (Modifier) -> Unit = { listModifier ->
                RoomList(
                    items = items,
                    selectedId = selected,
                    localId = localId,
                    availability = availability,
                    onSelect = { selectedId = it },
                    onNewRoom = { dialog = ShellDialog.CreateRoom },
                    onFind = { dialog = ShellDialog.QuickSwitcher },
                    modifier = listModifier,
                    liveCallRooms = if (voice) liveCalls.keys else emptySet(),
                )
            }
            val friendsPage: @Composable (Modifier) -> Unit = { pageModifier ->
                StubPage(
                    title = stringResource(Res.string.stub_friends_title),
                    headline = stringResource(Res.string.stub_friends_headline),
                    explanation = stringResource(Res.string.stub_friends_body),
                    modifier = pageModifier,
                )
            }
            val rail: @Composable () -> Unit = {
                Rail(
                    destination = destination,
                    onHome = { destination = RailDestination.Home },
                    inboxOpen = inboxOpen,
                    onFriends = { destination = RailDestination.Friends },
                    onInbox = { inboxOpen = !inboxOpen },
                    onSponsor = { dialog = ShellDialog.Sponsor },
                    onNewRoom = { dialog = ShellDialog.CreateRoom },
                )
            }
            val roomPane: @Composable (Modifier) -> Unit = { paneModifier ->
                RoomPane(
                    roomList = roomList,
                    local = local,
                    onSettings = { dialog = ShellDialog.Settings },
                    onEditProfile = { dialog = ShellDialog.EditProfile },
                    callBar = callBar,
                    modifier = paneModifier,
                )
            }
            // [onBack] returns to the room list from a stacked chat.
            val chat: @Composable (RoomListItem, (() -> Unit)?) -> Unit = { item, onBack ->
                val roomId = item.details.roomId
                val roomType = item.details.type
                val roomCall = liveCalls[roomId]
                ChatView(
                    runtime = runtime,
                    quotes = quotes,
                    roomId = roomId,
                    title = item.title,
                    localId = localId,
                    names = names,
                    availability = availability,
                    maxBytes = runtime.messaging.maxTextMessageBytes,
                    keepCopyMaxBytes = prefs.files.keepCopyMaxBytes,
                    onError = { session.showToast(it, ToastKind.Error) },
                    onNotice = { session.showToast(it, ToastKind.Info) },
                    lastReadAt = prefs.lastReadAt[roomKey(roomId)] ?: 0L,
                    onRoomRef = { selectedId = it },
                    activePanel = panel.takeIf { showRight },
                    onOpenThreads = { togglePanel(SidePanelKind.Threads) },
                    onOpenThread = { root, name, anchor ->
                        threadsController?.openThread(root, name, anchor)
                        panel = SidePanelKind.Threads
                        profileId = null
                        rightOverride = true
                    },
                    onOpenPinned = { togglePanel(SidePanelKind.Pinned) },
                    onOpenMembers = { togglePanel(SidePanelKind.Members) },
                    onOpenSearch = { togglePanel(SidePanelKind.Search) },
                    onLeave = { dialog = ShellDialog.LeaveRoom(roomId) },
                    onCloseView = { selectedId = null },
                    onAuthorClick = {
                        panel = SidePanelKind.Members; profileId = it; rightOverride = true
                    },
                    jumpTo = jump,
                    chatPrefs = prefs.chat,
                    mentionMembers = mentionMembers,
                    roomRefs = roomRefs,
                    trailingOverlay = {
                        if (!docked && !compact && showRight) {
                            Box(
                                Modifier.align(Alignment.TopEnd).fillMaxHeight()
                                    .padding(top = 8.dp, end = 8.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.bgApp)
                                    .then(
                                        if (panel == SidePanelKind.Members) {
                                            Modifier
                                        } else {
                                            Modifier.width(minOf(sidePanelWidth, overlaidPanelMax))
                                        },
                                    ),
                            ) { rightPanel(item.details, Modifier) }
                        }
                    },
                    onMarkRead = {
                        store.markRead(
                            roomId,
                            Clock.System.now().toEpochMilliseconds()
                        )
                    },
                    persistDraft = { store.saveDraft(roomId, it) },
                    share = shareFor?.takeIf { it.first == roomId }?.second,
                    onShareTaken = { shareFor = null },
                    callStrip = if (voice && (roomCall != null || roomType == RoomType.VOICE_CHANNEL)) {
                        {
                            CallStrip(
                                roomId = roomId,
                                call = roomCall,
                                current = currentCall,
                                localId = localId,
                                names = names,
                                speaking = speaking,
                                mutedForMe = mutedForMe,
                                onToggleUserMuted = calls::toggleUserMuted,
                                volumes = userVolumes,
                                streamVolumes = streamVolumes,
                                onUserVolume = calls::setUserVolume,
                                onStreamVolume = calls::setStreamVolume,
                                videos = callVideos,
                                cameras = videoCalls,
                                screens = if (screenShare) callScreens else null,
                                focused = focused,
                                poppedOut = poppedOut,
                                onFocus = calls::toggleFocus,
                                onFullView = calls::showFull,
                                onPopOut = if (windows != null) calls::popOut else null,
                                onBringBack = calls::bringBack,
                                onJoin = { calls.join(roomId) },
                                onLeave = calls::leave,
                                onMute = calls::toggleMute,
                                onDeafen = calls::toggleDeafen,
                                onCamera = if (videoCalls) calls::toggleCamera else null,
                                outputControl = outputControl,
                                mediaStalled = mediaStalled,
                            )
                        }
                    } else {
                        null
                    },
                    onStartCall = if (voice && roomType == RoomType.TEXT_CHANNEL && currentCall?.roomId != roomId) {
                        { calls.join(roomId) }
                    } else {
                        null
                    },
                    callLines = voice && roomType == RoomType.TEXT_CHANNEL,
                    callLive = roomId in liveCalls,
                    initialDraft = prefs.drafts[roomKey(roomId)] ?: "",
                    modifier = Modifier.fillMaxSize(),
                    onBack = onBack,
                )
            }
            Column(Modifier.fillMaxSize()) {
                TransportBanner(transportStatus, directLinkStatus)
                NewcomerStatusBanner(
                    state = newcomerState,
                    onShowCode = pendingInvite?.let { { showInvite = true } },
                    onCancel = { dialog = ShellDialog.ConfirmCancelOnboarding },
                )
                when (widthClass) {
                    WidthClass.Compact -> if (chatItem != null) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            chat(chatItem) { selectedId = null }
                            // Search, threads and pinned messages cover the chat (swallowing its taps); members and
                            // profiles are a sheet.
                            if (showRight && panel != SidePanelKind.Members) {
                                rightPanel(
                                    chatItem.details,
                                    Modifier.fillMaxSize().clickable(interactionSource = null, indication = null) { },
                                )
                            }
                        }
                    } else {
                        CompactTopBar(onMenu = { drawerOpen = true }, onFind = { dialog = ShellDialog.QuickSwitcher })
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when {
                                inboxOpen -> InboxPage(Modifier.fillMaxSize().background(colors.bgSurface))
                                destination == RailDestination.Friends -> friendsPage(Modifier.fillMaxSize())
                                else -> Column(Modifier.fillMaxSize()) {
                                    roomList(Modifier.weight(1f))
                                    callBar?.let {
                                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
                                        it()
                                    }
                                }
                            }
                        }
                        CompactNavBar(
                            local = local,
                            selected = when {
                                inboxOpen -> CompactTab.Inbox
                                destination == RailDestination.Friends -> CompactTab.Friends
                                else -> CompactTab.Chats
                            },
                            onSelect = { tab ->
                                when (tab) {
                                    CompactTab.Chats -> {
                                        inboxOpen = false
                                        destination = RailDestination.Home
                                    }

                                    CompactTab.Friends -> {
                                        inboxOpen = false
                                        destination = RailDestination.Friends
                                    }

                                    CompactTab.Inbox -> inboxOpen = true
                                    CompactTab.You -> youOpen = true
                                }
                            },
                        )
                    }

                    WidthClass.Medium -> Row(Modifier.weight(1f).fillMaxWidth()) {
                        rail()
                        when {
                            destination == RailDestination.Friends -> friendsPage(Modifier.weight(1f).fillMaxHeight())
                            chatItem == null -> roomPane(Modifier.weight(1f))
                            else -> Box(Modifier.weight(1f).fillMaxHeight()) { chat(chatItem) { selectedId = null } }
                        }
                    }

                    WidthClass.Expanded, WidthClass.Wide -> Row(Modifier.weight(1f).fillMaxWidth()) {
                        rail()
                        when (destination) {
                            RailDestination.Friends -> friendsPage(Modifier.weight(1f).fillMaxHeight())
                            RailDestination.Home -> {
                                roomPane(Modifier.width(ROOM_PANE_WIDTH))
                                Box(Modifier.weight(1f).fillMaxHeight()) {
                                    if (chatItem == null) {
                                        NoRoomSelected(items.take(RECENT_ROOMS_SHOWN).map { it.title })
                                    } else {
                                        chat(chatItem, null)
                                    }
                                }
                                if (showRight && docked && chatItem != null) {
                                    SidePanelDock(
                                        width = sidePanelWidth.takeIf { panel != SidePanelKind.Members },
                                        maxWidth = dockedPanelMax,
                                        onResized = { width ->
                                            session.prefsController.update {
                                                it.copy(
                                                    appearance = it.appearance.copy(
                                                        sidePanelWidth = width.value.roundToInt(),
                                                    ),
                                                )
                                            }
                                        },
                                    ) { rightPanel(chatItem.details, Modifier) }
                                }
                            }
                        }
                    }
                }
            }
            if (inboxOpen && !compact) InboxPopout(onDismiss = { inboxOpen = false })
            if (compact && chatItem != null && showRight && panel == SidePanelKind.Members) {
                YapBottomSheet(onDismiss = closePanel) { rightPanel(chatItem.details, Modifier.fillMaxWidth()) }
            }
        }
        if (drawerOpen) {
            RailDrawer(
                destination = destination,
                inboxOpen = inboxOpen,
                onHome = {
                    inboxOpen = false
                    destination = RailDestination.Home
                },
                onFriends = {
                    inboxOpen = false
                    destination = RailDestination.Friends
                },
                onInbox = { inboxOpen = true },
                onSponsor = { dialog = ShellDialog.Sponsor },
                onNewRoom = { dialog = ShellDialog.CreateRoom },
                onDismiss = { drawerOpen = false },
            )
        }
        if (youOpen) {
            YouSheet(
                local = local,
                onEditProfile = { dialog = ShellDialog.EditProfile },
                onSettings = { dialog = ShellDialog.Settings },
                onDismiss = { youOpen = false },
            )
        }

        val inviteBytes = pendingInvite
        if (showInvite && inviteBytes != null) {
            PendingInviteOverlay(
                inviteCode = remember(inviteBytes) { Base64Encoder.encode(inviteBytes) },
                newcomerState = newcomerState,
                addressPublished = transportStatus == LocalTransportStatus.Online,
                onCancelOnboarding = { dialog = ShellDialog.ConfirmCancelOnboarding },
                onDismiss = { showInvite = false },
                onCopied = { session.showToast(inviteCopiedMsg, ToastKind.Success) },
            )
        }
        // The full view of a stream: over the window, or in its own OS window (where [overlay] is false).
        @Composable
        fun StreamFullView(
            key: CallVideoKey,
            overlay: Boolean,
            fullscreen: Boolean,
            onToggleFullscreen: (() -> Unit)?,
            onPopOut: (() -> Unit)?,
            onClose: () -> Unit,
        ) {
            val name = names[key.account] ?: unknownUser
            val isScreen = key.kind == SourceKind.SCREEN
            val stopWatching: () -> Unit = { calls.stopWatchingStream(key.account) }
            CallFullView(
                key = key,
                title = if (isScreen) stringResource(Res.string.call_share_of, name) else name,
                video = videoFor(key, currentCall, localId),
                show = callVideos.show,
                mirrored = key.account == localId,
                streamVolume = if (isScreen) streamVolumes[key.account] ?: 1.0 else null,
                onStreamVolume = { calls.setStreamVolume(key.account, it) },
                onStopWatching = if (isScreen) stopWatching else null,
                onPopOut = onPopOut,
                onClose = onClose,
                fullscreen = fullscreen,
                onToggleFullscreen = onToggleFullscreen,
                overlay = overlay,
            )
        }
        fullView?.let { key ->
            // Composed after the shell's handler, so back closes the view and not the chat beneath it.
            BackPressHandler(onBack = calls::closeFull)
            StreamFullView(
                key = key,
                overlay = true,
                fullscreen = false,
                onToggleFullscreen = null,
                onPopOut = if (windows != null) ({ calls.popOut(key) }) else null,
                onClose = calls::closeFull,
            )
        }
        windows?.let { streams ->
            PoppedOutStreams(
                windows = streams,
                keys = poppedOut,
                theme = prefs.appearance.theme,
                title = { key -> stringResource(Res.string.call_share_of, names[key.account] ?: unknownUser) },
                onBringBack = calls::bringBack,
                fullView = { key, fullscreen, toggle, close ->
                    StreamFullView(
                        key = key,
                        overlay = false,
                        fullscreen = fullscreen,
                        onToggleFullscreen = toggle,
                        onPopOut = null,
                        onClose = close,
                    )
                },
            )
        }
        // One ringing call at a time, like Discord; the rest ring once it is answered or declined.
        val ringingRoom = if (voice) ringing.firstOrNull() else null
        if (ringingRoom != null) {
            val caller = liveCalls[ringingRoom]?.participants?.firstOrNull()?.account
            IncomingCallDialog(
                roomTitle = items.firstOrNull { it.details.roomId == ringingRoom }?.title ?: "",
                caller = caller?.let { names[it] } ?: unknownUser,
                callerId = caller,
                onAccept = {
                    calls.join(ringingRoom)
                    selectedId = ringingRoom
                    destination = RailDestination.Home
                },
                onDecline = { calls.decline(ringingRoom) },
            )
        }
        ShellOverlays(
            dialog = dialog,
            onDialog = { dialog = it },
            session = session,
            runtime = runtime,
            members = members,
            items = items,
            accounts = accounts,
            local = local,
            onOpenRoom = {
                selectedId = it
                destination = RailDestination.Home
            },
            onRoomLeft = { if (selectedId == it) selectedId = null },
            onOpenMessage = { roomId, messageId ->
                // Only the message knows its thread, so it is read before it opens.
                scope.launch {
                    val item =
                        runGuarded { runtime.messaging.getMessage(messageId) }.getOrNull() as? MessageDisplayItem.Text
                    if (item == null) session.showToast(unavailableMsg, ToastKind.Error) else openMessage(
                        roomId,
                        item,
                        null
                    )
                }
            },
            onShareTo = { roomId ->
                session.takeShare()?.let { shareFor = roomId to it }
                selectedId = roomId
                destination = RailDestination.Home
            },
            onCancelOnboardingConfirmed = cancelOnboarding,
        )
    }
}

/** The room list, drawn by [roomList] into the space it is given, with the local user's panel pinned below it. */
@Composable
private fun RoomPane(
    roomList: @Composable (Modifier) -> Unit,
    local: AccountView?,
    onSettings: () -> Unit,
    onEditProfile: () -> Unit,
    /** The call this device is in, above the user panel; null when not in one. */
    callBar: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Column(modifier.fillMaxHeight().background(colors.bgApp)) {
        roomList(Modifier.weight(1f).fillMaxWidth())
        callBar?.let {
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
            it()
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        UserPanel(local, onSettings = onSettings, onEditProfile = onEditProfile)
    }
}

/** A message to show once [roomId] is selected; [panel] is the side panel to keep open next to the chat. */
private class MessageToOpen(val roomId: RoomId, val item: MessageDisplayItem.Text, val panel: SidePanelKind?)
