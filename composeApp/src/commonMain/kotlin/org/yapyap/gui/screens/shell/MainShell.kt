package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.StubPage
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
import org.yapyap.gui.media.discardPreparedProfileImage
import org.yapyap.gui.media.prepareProfileImage
import org.yapyap.gui.media.yapImageLoader
import org.yapyap.gui.platform.pickImage
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.gui.platform.LocalPushToTalkHook
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.screens.setup.Base64Encoder
import org.yapyap.gui.screens.setup.NewcomerStatusBanner
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.CallController
import org.yapyap.gui.state.CallVideoKey
import org.yapyap.gui.state.ImageSourceCache
import org.yapyap.gui.state.LocalImageSources
import org.yapyap.gui.state.LocalProfileImages
import org.yapyap.gui.state.MarkController
import org.yapyap.gui.state.MessageNotifier
import org.yapyap.gui.state.PinnedController
import org.yapyap.gui.state.ProfileCache
import org.yapyap.gui.state.QuoteCache
import org.yapyap.gui.state.ReadStateStore
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.RoomMembersController
import org.yapyap.gui.state.RoomsController
import org.yapyap.gui.state.SearchController
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.state.SpacesController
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

private val WIDE_BREAKPOINT = 1150.dp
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
    val profileImages = remember(runtime) { ProfileCache(scope, runtime.identity, runtime.files) }
    LaunchedEffect(profileImages) { profileImages.start() }
    val imageSources = remember(runtime) { ImageSourceCache(scope, runtime.files) }
    LaunchedEffect(imageSources) { imageSources.start() }
    val embedPreviews = remember(http) { EmbedPreviews(http, Path(session.dataDirectory, "gui-cache")) }
    LaunchedEffect(embedPreviews) {
        val retention = session.prefsController.prefs.value.embeds.cacheRetentionDays.days
        imageLoader.diskCache?.let { embedPreviews.sweep(retention, it) }
    }
    // One lightbox for the whole shell: media opens over the window from the chat, a thread or a search result.
    var lightbox by remember { mutableStateOf<LightboxMedia?>(null) }
    val openLightbox: (LightboxMedia) -> Unit = remember { { lightbox = it } }
    val fileActions = rememberFileActions { session.showToast(it, ToastKind.Error) }
    CompositionLocalProvider(
        LocalFilesController provides filesController,
        LocalYapImageLoader provides imageLoader,
        LocalProfileImages provides profileImages,
        LocalImageSources provides imageSources,
        LocalEmbedPreviews provides embedPreviews,
        LocalUiPreferences provides session.prefsController,
        LocalOpenLightbox provides openLightbox,
    ) {
        Box(modifier.fillMaxSize()) {
            ShellContent(session, runtime, transportStatus, directLinkStatus, Modifier.fillMaxSize())
            lightbox?.let { Lightbox(it, fileActions, onClose = { lightbox = null }) }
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
    val spacesController = remember(runtime) {
        SpacesController(
            scope, runtime, session.prefsController, roomsController.items,
            ::pickImage, ::prepareProfileImage, ::discardPreparedProfileImage,
        ) { text, kind -> session.showToast(text, kind) }
    }
    val notifier = remember(runtime) { MessageNotifier(scope, runtime, session, roomsController.items) }
    LaunchedEffect(notifier) { notifier.start() }
    val taskbarBadge = remember(runtime) {
        TaskbarBadgeController(scope, roomsController.items, session.taskbarBadge)
    }
    LaunchedEffect(taskbarBadge) { taskbarBadge.start() }
    val members = remember(runtime) {
        RoomMembersController(scope, runtime) { text, kind -> session.showToast(text, kind) }
    }
    val store = remember(session) { ReadStateStore(session) }
    val voice = LocalCapabilities.current.voice
    val videoCalls = LocalCapabilities.current.video
    val screenShare = LocalCapabilities.current.screenShare
    val calls = remember(runtime) {
        CallController(scope, runtime.calls, runtime.media, session.prefsController) {
            session.showToast(it, ToastKind.Error)
        }
    }
    LaunchedEffect(calls) { calls.start() }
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
    // The one room list: every room the shell can open, the rooms of spaces (hidden ones included) among them.
    val allItems by roomsController.items.collectAsState()
    val items = remember(allItems) { allItems.filter { it.details.spaceId == null } }
    val spaces by spacesController.spaces.collectAsState()
    val rail by spacesController.rail.collectAsState()
    val offers by spacesController.offers.collectAsState()
    val spacesBusy by spacesController.busy.collectAsState()
    val handingOver by spacesController.handingOver.collectAsState()
    val accounts by runtime.identity.accounts.collectAsState(initial = emptyList())
    val local by runtime.identity.localAccount.collectAsState(initial = null)
    val localId = local?.accountId
    val names = remember(accounts) { accounts.associate { it.accountId to it.displayName } }
    val availability = remember(accounts) { accounts.associate { it.accountId to it.availability.label } }
    val accountMap = remember(accounts) { accounts.associateBy { it.accountId } }

    val unknownUser = stringResource(Res.string.room_unknown_user)
    val roomRefs =
        remember(allItems) { allItems.filter { it.openable }.map { RoomCandidate(it.details.roomId, it.title) } }
    var selectedId by remember { mutableStateOf<RoomId?>(null) }
    val selectedItem =
        remember(allItems, selectedId) { allItems.firstOrNull { it.openable && it.details.roomId == selectedId } }
    val selected = selectedItem?.details?.roomId
    // A room of a space is muted or hidden, never left, and holds no calls but its own voice room's.
    val selectedSpaceId = selectedItem?.details?.spaceId
    val selectedSpace =
        remember(spaces, selectedSpaceId) { spaces.firstOrNull { it.details.spaceId == selectedSpaceId } }
    val inSpace = selectedSpaceId != null
    val spaceRoles = remember(selectedSpace) { selectedSpace?.let { SpaceRoles.custom(it.details) }.orEmpty() }
    val nameColours = remember(selectedSpace) { selectedSpace?.let { SpaceRoles.nameColours(it.details) }.orEmpty() }
    val access = selectedItem?.access ?: RoomAccess.NONE_SELECTED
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
    val marks = remember(selected) {
        selected?.let { room ->
            MarkController(session.scope, runtime.messaging, room) { session.showToast(it, ToastKind.Error) }
        }
    }
    DisposableEffect(marks) {
        val unregister = marks?.let { session.onBeforeStop(it::flushAll) }
        onDispose {
            unregister?.invoke()
            marks?.dispose()
        }
    }
    val pinnedController = remember(selected) {
        selected?.let { room ->
            PinnedController(scope, runtime.messaging, room) { session.showToast(it, ToastKind.Error) }
        }
    }
    DisposableEffect(pinnedController) {
        pinnedController?.start()
        onDispose { pinnedController?.dispose() }
    }
    val quotes = remember(runtime) { QuoteCache(scope, runtime.messaging) }
    val searchController = remember(runtime) {
        SearchController(scope, runtime.messaging) { session.showToast(it, ToastKind.Error) }
    }
    LaunchedEffect(searchController, selected) { searchController.setRoom(selected) }
    var destination by remember { mutableStateOf<RailDestination>(RailDestination.Home) }
    // The room last shown at Home and in each space, for this window.
    var lastRooms by remember { mutableStateOf(emptyMap<RailDestination, RoomId>()) }
    val spacesView = remember { SpacesViewState() }
    val openSpace = (destination as? RailDestination.Space)?.let { open ->
        spaces.firstOrNull { it.details.spaceId == open.spaceId }
    }

    /** Shows [roomId] (or nothing) in the pane that lists it. */
    fun select(roomId: RoomId?) {
        selectedId = roomId
        if (roomId == null) lastRooms = lastRooms - destination else destination = destinationOf(spaces, roomId)
    }

    fun openDestination(target: RailDestination) {
        destination = target
        selectedId = roomToOpen(target, spaces, items, lastRooms[target])
    }
    // A room opened before its space is listed, or a space that went away, settles here.
    LaunchedEffect(spaces, selectedId) {
        val room = selectedId
        if (room != null) {
            val home = destinationOf(spaces, room)
            destination = home
            lastRooms = lastRooms + (home to room)
        }
    }
    LaunchedEffect(openSpace == null, destination) {
        if (destination is RailDestination.Space && openSpace == null) openDestination(RailDestination.Home)
    }
    var dialog by remember { mutableStateOf<ShellDialog?>(null) }
    // Member panel visibility: a manual toggle wins, but it resets whenever the window crosses
    // the wide/narrow breakpoint (shrinking hides the panel, growing shows it).
    var rightOverride by remember { mutableStateOf<Boolean?>(null) }
    var panel by remember(selected) { mutableStateOf(SidePanelKind.Members) }
    var jump by remember(selected) { mutableStateOf<MessageJump?>(null) }
    // A message to show waits here until its room is the selected one, then opens in its chat or thread.
    var pendingOpen by remember { mutableStateOf<MessageToOpen?>(null) }
    LaunchedEffect(pendingOpen, selected, threadsController) {
        val open = pendingOpen ?: return@LaunchedEffect
        if (open.roomId != selected || threadsController == null) return@LaunchedEffect
        val root = open.item.threadRoot
        if (root == null) {
            jump = MessageJump(open.item.messageId)
            // The panel resets with the room; the panel the message was opened from stays in view next to it.
            open.panel?.let {
                panel = it
                rightOverride = true
            }
        } else {
            threadsController.openThread(root, null, anchor = open.item.messageId)
            panel = SidePanelKind.Threads
            rightOverride = true
        }
        pendingOpen = null
    }
    fun openMessage(roomId: RoomId, item: MessageDisplayItem.Text, panel: SidePanelKind?) {
        pendingOpen = MessageToOpen(roomId, item, panel)
        if (roomId != selected || destination == RailDestination.Friends) select(roomId)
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

    val overlayOpen = dialog != null || showInvite
    val shellFocus = remember { FocusRequester() }
    LaunchedEffect(overlayOpen) { if (!overlayOpen) shellFocus.requestFocus() }
    fun openAdjacentRoom(step: Int) {
        adjacentRoom(navigableRooms(destination, spaces, items, spacesView.revealed), selected, step)?.let(::select)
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
                allItems.forEach { store.markRead(it.details.roomId, now) }
            }
        }
    }

    // Rail and room list have fixed widths, chat takes the rest; the member panel is docked when wide
    // and floats over the chat otherwise. Overlays are siblings below, so they never push the row.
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
            // One breakpoint decides docked vs overlaid panel, so the two branches are complementary.
            val wide = maxWidth >= WIDE_BREAKPOINT
            LaunchedEffect(wide) { rightOverride = null }
            val showRight = rightOverride ?: wide
            val closePanel = { rightOverride = false }
            val sidePanelWidth = prefs.appearance.sidePanelWidth.dp
            val dockedPanelMax = maxWidth - RAIL_WIDTH - ROOM_PANE_WIDTH - CHAT_MIN_WIDTH
            val overlaidPanelMax = maxWidth - RAIL_WIDTH

            // A header button opens its panel, or closes it when it is already the one showing.
            fun togglePanel(kind: SidePanelKind) {
                if (showRight && panel == kind) {
                    closePanel()
                } else {
                    panel = kind
                    rightOverride = true
                }
            }

            val rightPanel: @Composable (RoomDetails) -> Unit = { details ->
                when (panel) {
                    SidePanelKind.Members -> if (selectedSpace != null) {
                        SpaceMembersPanel(
                            members = selectedSpace.details.members,
                            roles = spaceRoles,
                            accounts = accountMap,
                            localId = localId,
                            onOpenProfile = { dialog = ShellDialog.UserProfile(it, selectedSpaceId) },
                            onClose = closePanel,
                        )
                    } else {
                        RightPanel(
                            details = details,
                            accounts = accountMap,
                            localId = localId,
                            onClose = closePanel,
                            onAddMembers = { dialog = ShellDialog.AddMembers(details.roomId) },
                            onManageMember = { dialog = ShellDialog.ManageMember(details.roomId, it) },
                            onCopyRoomId = {
                                copyToClipboard(details.roomId.value.toString())
                                session.showToast(roomCopiedMsg, ToastKind.Success)
                            },
                        )
                    }

                    SidePanelKind.Search -> SearchPanel(
                        controller = searchController,
                        quotes = quotes,
                        names = names,
                        availability = availability,
                        localId = localId,
                        roomNames = roomNames,
                        timestamps24h = prefs.chat.timestamps24h,
                        onOpen = { hit -> openMessage(hit.roomId, hit.item, SidePanelKind.Search) },
                        onRoomRef = ::select,
                        onError = { message -> session.showToast(message, ToastKind.Error) },
                        onClose = closePanel,
                    )

                    SidePanelKind.Pinned -> pinnedController?.let {
                        PinnedPanel(
                            controller = it,
                            names = names,
                            use24h = prefs.chat.timestamps24h,
                            onOpen = { item ->
                                val root = item.threadRoot
                                if (root == null) {
                                    jump = MessageJump(item.messageId)
                                } else {
                                    threadsController?.openThread(root, null, item.messageId)
                                    panel = SidePanelKind.Threads
                                }
                            },
                            onClose = closePanel,
                        )
                    }

                    SidePanelKind.Threads -> if (threadsController != null && marks != null) {
                        ThreadsPanel(
                            controller = threadsController,
                            quotes = quotes,
                            names = names,
                            availability = availability,
                            localId = localId,
                            roomNames = roomNames,
                            chatPrefs = prefs.chat,
                            maxBytes = runtime.messaging.maxTextMessageBytes,
                            maxNameChars = runtime.messaging.maxThreadNameChars,
                            marks = marks,
                            access = access,
                            mentionMembers = mentionMembers,
                            roomRefs = roomRefs,
                            onAuthorClick = { account -> dialog = ShellDialog.UserProfile(account, selectedSpaceId) },
                            onRoomRef = ::select,
                            onError = { message -> session.showToast(message, ToastKind.Error) },
                            onNotice = { message -> session.showToast(message, ToastKind.Info) },
                            onOpenInChat = { id -> jump = MessageJump(id) },
                            onClose = closePanel,
                        )
                    }
                }
            }
            Column(Modifier.fillMaxSize()) {
                TransportBanner(transportStatus, directLinkStatus)
                if (handingOver) HandoverBanner()
                NewcomerStatusBanner(
                    state = newcomerState,
                    onShowCode = pendingInvite?.let { { showInvite = true } },
                    onCancel = { dialog = ShellDialog.ConfirmCancelOnboarding },
                )
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Rail(
                        destination = destination,
                        spaces = spaces,
                        rail = rail,
                        spaceActions = SpaceRailActions(
                            onSelect = { openDestination(RailDestination.Space(it)) },
                            onMoveSpace = spacesController::moveSpace,
                            onMoveFolder = spacesController::moveFolder,
                            onStack = spacesController::stack,
                            onToggleFolder = spacesController::toggleFolder,
                            onStyleFolder = spacesController::styleFolder,
                        ),
                        onHome = { openDestination(RailDestination.Home) },
                        inboxOpen = inboxOpen,
                        inboxBadge = pendingInvitationCount(offers),
                        onFriends = { openDestination(RailDestination.Friends) },
                        onInbox = { inboxOpen = !inboxOpen },
                        onNewSpace = { dialog = ShellDialog.CreateSpace },
                        onSponsor = { dialog = ShellDialog.Sponsor },
                    )
                    when (destination) {
                        RailDestination.Friends -> StubPage(
                            title = stringResource(Res.string.stub_friends_title),
                            headline = stringResource(Res.string.stub_friends_headline),
                            explanation = stringResource(Res.string.stub_friends_body),
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )

                        RailDestination.Home, is RailDestination.Space -> {
                            RoomPane(
                                local = local,
                                onSettings = { dialog = ShellDialog.Settings },
                                onEditProfile = { dialog = ShellDialog.EditProfile },
                                callBar = currentCall?.takeIf { voice }?.let { call ->
                                    {
                                        CallBar(
                                            roomTitle = allItems.firstOrNull { it.details.roomId == call.roomId }?.title
                                                ?: "",
                                            call = call,
                                            onOpenRoom = { select(call.roomId) },
                                            onMute = calls::toggleMute,
                                            onDeafen = calls::toggleDeafen,
                                            onCamera = if (videoCalls) calls::toggleCamera else null,
                                            onLeave = calls::leave,
                                        )
                                    }
                                },
                            ) {
                                if (openSpace != null) {
                                    SpacePane(
                                        space = openSpace,
                                        selectedId = selected,
                                        liveCallRooms = if (voice) liveCalls.keys else emptySet(),
                                        busy = spacesBusy,
                                        state = spacesView,
                                        actions = SpacePaneActions(
                                            onSelect = ::select,
                                            onOpenProfile = { dialog = ShellDialog.SpaceProfile(it) },
                                            onInvite = { dialog = ShellDialog.InviteToSpace(it) },
                                            onLeave = { dialog = ShellDialog.LeaveSpace(it) },
                                            onNewRoom = { dialog = ShellDialog.CreateSpaceRoom(it) },
                                            onToggleMuted = spacesController::toggleMuted,
                                            onToggleHidden = spacesController::toggleHidden,
                                            onPlaceRoom = { roomId, slot, onSettled ->
                                                spacesController.placeRoom(openSpace, roomId, slot, onSettled)
                                            },
                                            onMoveToCategory = { roomId, category, onDone ->
                                                spacesController.moveRoomToCategory(openSpace, roomId, category, onDone)
                                            },
                                            onRenameCategory = { from, to, onDone ->
                                                spacesController.renameCategory(openSpace, from, to, onDone)
                                            },
                                            onSetArchived = { roomId, archived ->
                                                spacesController.setRoomArchived(
                                                    openSpace.details.spaceId,
                                                    roomId,
                                                    archived,
                                                )
                                            },
                                        ),
                                    )
                                } else {
                                    RoomList(
                                        items = items,
                                        selectedId = selected,
                                        localId = local?.accountId,
                                        availability = availability,
                                        onSelect = ::select,
                                        onNewRoom = { dialog = ShellDialog.CreateRoom },
                                        onFind = { dialog = ShellDialog.QuickSwitcher },
                                        modifier = Modifier.fillMaxSize(),
                                        liveCallRooms = if (voice) liveCalls.keys else emptySet(),
                                    )
                                }
                            }
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                if (selectedItem == null || marks == null) {
                                    NoRoomSelected(
                                        openSpace?.let { listOf(it.details.name) }
                                            ?: items.take(RECENT_ROOMS_SHOWN).map { it.title },
                                    )
                                } else {
                                    val roomId = selectedItem.details.roomId
                                    val roomType = selectedItem.details.type
                                    val roomCall = liveCalls[roomId]
                                    ChatView(
                                        runtime = runtime,
                                        quotes = quotes,
                                        roomId = roomId,
                                        title = selectedItem.title,
                                        localId = localId,
                                        names = names,
                                        nameColours = nameColours,
                                        availability = availability,
                                        maxBytes = runtime.messaging.maxTextMessageBytes,
                                        keepCopyMaxBytes = prefs.files.keepCopyMaxBytes,
                                        onError = { session.showToast(it, ToastKind.Error) },
                                        onNotice = { session.showToast(it, ToastKind.Info) },
                                        lastReadAt = prefs.lastReadAt[roomKey(roomId)] ?: 0L,
                                        onRoomRef = ::select,
                                        activePanel = panel.takeIf { showRight },
                                        onOpenThreads = { togglePanel(SidePanelKind.Threads) },
                                        onOpenThread = { root, name, anchor ->
                                            threadsController?.openThread(root, name, anchor)
                                            panel = SidePanelKind.Threads
                                            rightOverride = true
                                        },
                                        onOpenPinned = { togglePanel(SidePanelKind.Pinned) },
                                        onOpenMembers = { togglePanel(SidePanelKind.Members) },
                                        onOpenSearch = { togglePanel(SidePanelKind.Search) },
                                        onLeave = if (!inSpace) {
                                            { dialog = ShellDialog.LeaveRoom(roomId) }
                                        } else {
                                            null
                                        },
                                        onCloseView = { select(null) },
                                        onAuthorClick = { dialog = ShellDialog.UserProfile(it, selectedSpaceId) },
                                        jumpTo = jump,
                                        chatPrefs = prefs.chat,
                                        mentionMembers = mentionMembers,
                                        roomRefs = roomRefs,
                                        newerContent = selectedItem.details.hasNewerContent,
                                        trailingOverlay = {
                                            if (!wide && showRight) {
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
                                                ) { rightPanel(selectedItem.details) }
                                            }
                                        },
                                        marks = marks,
                                        access = access,
                                        onMarkRead = {
                                            store.markRead(
                                                roomId,
                                                Clock.System.now().toEpochMilliseconds()
                                            )
                                        },
                                        persistDraft = { store.saveDraft(roomId, it) },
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
                                                    mediaStalled = mediaStalled,
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                        onStartCall = if (voice && !inSpace && roomType == RoomType.TEXT_CHANNEL && currentCall?.roomId != roomId) {
                                            { calls.join(roomId) }
                                        } else {
                                            null
                                        },
                                        callLines = voice && !inSpace && roomType == RoomType.TEXT_CHANNEL,
                                        callLive = roomId in liveCalls,
                                        initialDraft = prefs.drafts[roomKey(roomId)] ?: "",
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                            if (showRight && wide && selectedItem != null) {
                                SidePanelDock(
                                    width = sidePanelWidth.takeIf { panel != SidePanelKind.Members },
                                    maxWidth = dockedPanelMax,
                                    onResized = { width ->
                                        session.prefsController.update {
                                            it.copy(appearance = it.appearance.copy(sidePanelWidth = width.value.roundToInt()))
                                        }
                                    },
                                ) { rightPanel(selectedItem.details) }
                            }
                        }
                    }
                }
            }
            if (inboxOpen) {
                InboxPopout(
                    offers = offers,
                    inviterNames = names,
                    use24h = prefs.chat.timestamps24h,
                    busy = spacesBusy,
                    onAcceptOffer = spacesController::acceptOffer,
                    onDismissOffer = spacesController::dismissOffer,
                    onDismiss = { inboxOpen = false },
                )
            }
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
                roomTitle = allItems.firstOrNull { it.details.roomId == ringingRoom }?.title ?: "",
                caller = caller?.let { names[it] } ?: unknownUser,
                callerId = caller,
                onAccept = {
                    calls.join(ringingRoom)
                    select(ringingRoom)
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
            spacesController = spacesController,
            items = allItems,
            accounts = accounts,
            local = local,
            spaces = spaces,
            onOpenRoom = ::select,
            onRoomLeft = { if (selectedId == it) select(null) },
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
            onCancelOnboardingConfirmed = cancelOnboarding,
        )
    }
}

/** The left pane: [list] (the Home room list or a space's rooms) with the call bar and the local user's panel pinned below it. */
@Composable
private fun RoomPane(
    local: AccountView?,
    onSettings: () -> Unit,
    onEditProfile: () -> Unit,
    /** The call this device is in, above the user panel; null when not in one. */
    callBar: (@Composable () -> Unit)?,
    list: @Composable () -> Unit,
) {
    val colors = yapColors
    Column(Modifier.width(ROOM_PANE_WIDTH).fillMaxHeight().background(colors.bgApp)) {
        Box(Modifier.weight(1f).fillMaxWidth()) { list() }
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
