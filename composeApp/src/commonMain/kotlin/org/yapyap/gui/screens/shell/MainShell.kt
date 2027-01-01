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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.PanelResizeHandle
import org.yapyap.gui.components.SheetContent
import org.yapyap.gui.components.SystemBars
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapBottomSheet
import org.yapyap.gui.components.swallowTaps
import org.yapyap.gui.composer.MentionCandidate
import org.yapyap.gui.composer.RoomCandidate
import org.yapyap.gui.embeds.EmbedPreviews
import org.yapyap.gui.embeds.LocalEmbedPreviews
import org.yapyap.gui.embeds.embedHttpClient
import org.yapyap.gui.files.AttachedFile
import org.yapyap.gui.files.FilesController
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.files.rememberFileActions
import org.yapyap.gui.media.Lightbox
import org.yapyap.gui.media.LightboxMedia
import org.yapyap.gui.media.LocalOpenLightbox
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.discardPreparedProfileImage
import org.yapyap.gui.media.prepareProfileImage
import org.yapyap.gui.media.yapImageLoader
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.gui.platform.LocalPictureInPicture
import org.yapyap.gui.platform.askCallPermissions
import org.yapyap.gui.platform.askCameraPermission
import org.yapyap.gui.platform.pickImage
import org.yapyap.gui.platform.pictureInPictureActive
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.screens.friends.FriendsHome
import org.yapyap.gui.screens.settings.betaVersionsSetting
import org.yapyap.gui.screens.setup.InviteCodec
import org.yapyap.gui.screens.setup.NewcomerStatusBanner
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.session.IncomingShare
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.AccountSettingsController
import org.yapyap.gui.state.CallController
import org.yapyap.gui.state.CallPlacement
import org.yapyap.gui.state.CallRoom
import org.yapyap.gui.state.FriendsController
import org.yapyap.gui.state.ImageSourceCache
import org.yapyap.gui.state.LocalImageSources
import org.yapyap.gui.state.LocalProfileImages
import org.yapyap.gui.state.MarkController
import org.yapyap.gui.state.PinnedController
import org.yapyap.gui.state.ProfileCache
import org.yapyap.gui.state.QuoteCache
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomListView
import org.yapyap.gui.state.RoomMembersController
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.gui.state.RoomsController
import org.yapyap.gui.state.SearchController
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.state.SpacesController
import org.yapyap.gui.state.TaskbarBadgeController
import org.yapyap.gui.state.ThreadsController
import org.yapyap.gui.state.UpdateController
import org.yapyap.gui.state.callPlacement
import org.yapyap.gui.state.canLeave
import org.yapyap.gui.state.catchingUp
import org.yapyap.gui.state.isReadOnly
import org.yapyap.gui.state.listedIn
import org.yapyap.gui.state.offersFromUnblocked
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.state.roomRingingHere
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.ShownStatus
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_message_unavailable
import yapyap.composeapp.generated.resources.mention_unknown_room
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.toast_invite_copied
import yapyap.composeapp.generated.resources.toast_onboarding_cancel_failed
import yapyap.composeapp.generated.resources.toast_onboarding_cancelled
import yapyap.composeapp.generated.resources.toast_room_copied
import yapyap.composeapp.generated.resources.update_failed

/** How far the room list can be dragged. */
private val ROOM_PANE_MIN = 240.dp
private val ROOM_PANE_MAX = 360.dp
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
        LocalProfileImages provides profileImages,
        LocalImageSources provides imageSources,
        LocalEmbedPreviews provides embedPreviews,
        LocalUiPreferences provides session.prefsController,
        LocalOpenLightbox provides openLightbox,
        LocalOpenSheet provides openSheet,
    ) {
        Box(modifier.fillMaxSize()) {
            ShellContent(session, runtime, transportStatus, directLinkStatus, Modifier.fillMaxSize())
            // Over the shell, so they would cover the call's video too.
            if (pictureInPictureActive()) return@Box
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
    val roomsController = remember(runtime) { RoomsController(scope, runtime) }
    LaunchedEffect(roomsController) { roomsController.start() }
    val accountSettings = remember(runtime) {
        AccountSettingsController(scope, runtime.accountSettings) { text, kind -> session.showToast(text, kind) }
    }
    val heldSettings by accountSettings.settings.collectAsState()
    val chosenStatus = heldSettings?.chosenStatus?.takeIf { !LocalReadOnly.current }
    val friendsController = remember(runtime) {
        FriendsController(
            scope, runtime.friends, runtime.identity.accounts, runtime.accountSettings,
        ) { text, kind -> session.showToast(text, kind) }
    }
    val relations by friendsController.relations.collectAsState()
    val friendsListing by friendsController.listing.collectAsState()
    val unseenRequests by friendsController.unseen.collectAsState()
    // The notifications come from the session's own notifier, which runs while the node does (YapSession).
    val spacesController = remember(runtime) {
        SpacesController(
            scope, runtime, session.prefsController, accountSettings, roomsController.items,
            ::pickImage, ::prepareProfileImage, ::discardPreparedProfileImage,
        ) { text, kind -> session.showToast(text, kind) }
    }
    val taskbarBadge = remember(runtime) { TaskbarBadgeController(scope, roomsController.items, session.taskbarBadge) }
    LaunchedEffect(taskbarBadge) { taskbarBadge.start() }
    val updateFailed = stringResource(Res.string.update_failed)
    val updateController = remember(runtime) {
        UpdateController(
            scope, runtime.updates, session.updater, session.windowFocused,
            betaVersions = { betaVersionsSetting(runtime.config.settings.value)?.value == true },
            checkForUpdates = runtime::checkForUpdates,
        ) {
            session.showToast(updateFailed, ToastKind.Error)
        }
    }
    LaunchedEffect(updateController) { updateController.start() }
    val updateNotice by updateController.notice.collectAsState()
    val members = remember(runtime) {
        RoomMembersController(scope, runtime) { text, kind -> session.showToast(text, kind) }
    }
    val shellWatched by session.watched.collectAsState()
    val unread by runtime.messaging.unread.collectAsState()
    val ringsHere by remember(runtime) { session.ringsHere(runtime) }.collectAsState(false)
    val hintWindow = prefs.chat.catchUpHintWindow
    val loadingNewest by remember(runtime, hintWindow) { catchingUp(runtime.messaging.missingNewest, hintWindow) }.collectAsState(emptySet())
    val unwakeable by runtime.push.unwakeableAccounts.collectAsState()
    val voice = LocalCapabilities.current.voice
    val videoCalls = LocalCapabilities.current.video
    val voiceDetector = LocalCapabilities.current.voiceDetection
    val desktopAudio = LocalCapabilities.current.desktopAudio
    val calls = remember(runtime) {
        CallController(
            scope, runtime.calls, runtime.media, session.prefsController,
            askPermissions = ::askCallPermissions,
            askCamera = ::askCameraPermission,
            voiceDetector = voiceDetector,
            desktopAudio = desktopAudio,
        ) { session.showToast(it, ToastKind.Error) }
    }
    LaunchedEffect(calls) { calls.start() }
    // The system shows the app as a small window over other apps, so only the call's video is drawn.
    val pictureInPicture = LocalPictureInPicture.current
    val inPicture = pictureInPictureActive()
    val ringing by calls.ringing.collectAsState()
    // The one room list: every room the shell can open, the rooms of spaces (hidden ones included) among them.
    val allItems by roomsController.items.collectAsState()
    // Home lists the standalone rooms placed on Main; the requests and the blocked rooms are views of their own.
    val items = remember(allItems) { listedIn(allItems, RoomListView.MAIN) }
    val roomListEntries = remember(allItems) { roomListEntries(allItems) }
    var roomListView by remember { mutableStateOf(RoomListView.MAIN) }
    var archivedOpen by remember { mutableStateOf(false) }
    val spaces by spacesController.spaces.collectAsState()
    val rail by spacesController.rail.collectAsState()
    val allOffers by spacesController.offers.collectAsState()
    val offers = remember(allOffers, relations) { offersFromUnblocked(allOffers, relations.blocked) }
    val spacesBusy by spacesController.busy.collectAsState()
    val handingOver by spacesController.handingOver.collectAsState()
    val accounts by runtime.identity.accounts.collectAsState(initial = emptyList())
    val local by runtime.identity.localAccount.collectAsState(initial = null)
    val localId = local?.accountId
    val readOnly = isReadOnly(local)
    val names = remember(accounts) { accounts.associate { it.accountId to it.displayName } }
    val availability = remember(accounts) { accounts.associate { it.accountId to it.availability } }
    val accountMap = remember(accounts) { accounts.associateBy { it.accountId } }

    val unknownUser = stringResource(Res.string.room_unknown_user)
    val roomRefs =
        remember(allItems) { allItems.filter { it.openable }.map { RoomCandidate(it.details.roomId, it.title) } }
    var selectedId by remember { mutableStateOf<RoomId?>(null) }
    // A DM nothing is stored of yet is not in the list: it opens from its details, and the first write stores it.
    var unlistedDm by remember { mutableStateOf<RoomListItem?>(null) }
    LaunchedEffect(selectedId, allItems) {
        val id = selectedId
        if (id == null || allItems.any { it.details.roomId == id }) {
            unlistedDm = null
        } else if (unlistedDm?.details?.roomId != id) {
            unlistedDm = runGuarded { runtime.rooms.room(id) }.getOrNull()
                ?.takeIf { it.type == RoomType.DIRECT }
                ?.let { roomsController.itemFor(it) }
        }
    }
    val selectedItem = remember(allItems, unlistedDm, selectedId) {
        (allItems + listOfNotNull(unlistedDm)).firstOrNull { it.openable && it.details.roomId == selectedId }
    }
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
    // The room whose chat was closed last at Home and in each space: a swipe on a phone's list brings it back.
    var leftRooms by remember { mutableStateOf(emptyMap<RailDestination, RoomId>()) }
    val chatSwipe = remember { ChatSwipeState() }
    // Files picked in a room but not sent yet, for when its chat opens again.
    val trays = remember { mutableMapOf<RoomId, List<AttachedFile>>() }
    val spacesView = remember { SpacesViewState() }
    val openSpace = (destination as? RailDestination.Space)?.let { open ->
        spaces.firstOrNull { it.details.spaceId == open.spaceId }
    }

    /** Shows [roomId] (or nothing) in the pane that lists it. */
    fun select(roomId: RoomId?) {
        val left = selectedId
        if (roomId == null && left != null) leftRooms = leftRooms + (destination to left)
        selectedId = roomId
        if (roomId == null) lastRooms = lastRooms - destination else destination = destinationOf(spaces, roomId)
    }

    /** Opens the DM with [account], stored or not. */
    fun openDirect(account: AccountId) {
        scope.launch { runGuarded { runtime.rooms.directRoom(account) }.getOrNull()?.let(::select) }
    }

    fun openDestination(target: RailDestination) {
        destination = target
        selectedId = roomToOpen(target, spaces, items, lastRooms[target])
    }
    val spaceActions = SpaceRailActions(
        onSelect = { openDestination(RailDestination.Space(it)) },
        onMoveSpace = spacesController::moveSpace,
        onMoveSpaceUp = spacesController::moveSpaceUp,
        onMoveSpaceDown = spacesController::moveSpaceDown,
        onMoveFolder = spacesController::moveFolder,
        onMoveFolderUp = spacesController::moveFolderUp,
        onMoveFolderDown = spacesController::moveFolderDown,
        onStack = spacesController::stack,
        onToggleFolder = spacesController::toggleFolder,
        onStyleFolder = spacesController::styleFolder,
    )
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
    val callScreens = remember(calls) {
        CallScreens(
            share = { dialog = ShellDialog.ShareScreen },
            stop = calls::stopSharing,
            watch = calls::watchStream,
            stopWatching = calls::stopWatchingStream,
        )
    }
    val shellCalls = rememberShellCalls(calls, runtime.media.devices, prefs.voice, names, localId, callScreens)
    val currentCall = shellCalls.current
    val pushToTalkHooked = pushToTalkHooked(calls, prefs.voice.pushToTalkKey, inCall = currentCall != null)
    // A room outside a space, whose admins manage its members from their profile; a space manages its own.
    val profileRoomId = selectedId.takeIf { !inSpace && destination != RailDestination.Friends }
    fun openProfile(account: AccountId) {
        dialog = ShellDialog.UserProfile(account, selectedSpaceId, profileRoomId)
    }
    /** Closes the chat of a room that was left or archived. */
    fun putAway(roomId: RoomId) {
        if (selectedId == roomId) select(null)
    }

    fun archiveRoom(roomId: RoomId) {
        val details = allItems.firstOrNull { it.details.roomId == roomId }?.details ?: return
        if (canLeave(details, localId)) {
            dialog = ShellDialog.ArchiveRoom(roomId)
        } else {
            accountSettings.setHidden(roomId, true)
            putAway(roomId)
        }
    }
    fun memberActions(roomId: RoomId) = RoomMemberActions(
        onGrantAdmin = { members.grantAdmin(roomId, it) },
        onRevokeAdmin = { members.revokeAdmin(roomId, it) },
        onRemove = { dialog = ShellDialog.RemoveMember(roomId, it) },
    )
    val accountActions = remember(localId, selectedSpaceId, profileRoomId) {
        AccountActions(
            friends = friendsController,
            localId = localId,
            onProfile = ::openProfile,
            onMessage = ::openDirect,
            onBlock = { dialog = ShellDialog.ConfirmBlock(it) },
        )
    }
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
        select(roomId)
        session.roomOpened()
    }
    // A call answered in the ringing dialog or from its notification. It stays the one to answer, which keeps it from
    // ringing, until the join is through.
    val callToAnswer by session.callToAnswer.collectAsState()
    LaunchedEffect(callToAnswer) {
        val roomId = callToAnswer ?: return@LaunchedEffect
        select(roomId)
        if (!readOnly) calls.join(roomId).join()
        session.callAnswered()
    }
    // Content shared from another app asks which room it goes to; that room's chat then takes it.
    val incomingShare by session.incomingShare.collectAsState()
    LaunchedEffect(incomingShare) { if (incomingShare != null) dialog = ShellDialog.ShareTo }
    var shareFor by remember { mutableStateOf<Pair<RoomId, IncomingShare>?>(null) }
    val callPane = remember(selected, currentCall?.roomId == selected) { CallPaneState() }
    fun openCall() {
        val roomId = currentCall?.roomId ?: return
        callPane.chatAsked = false
        select(roomId)
    }
    val smallCall = rememberSmallCall(shellCalls, ::openCall)
    // What the open room shows of its call. A room of a space holds none but its own voice channel's.
    val callRoom = selectedItem?.takeIf { voice }?.details?.let { details ->
        CallRoom(
            voiceChannel = details.type == RoomType.VOICE_CHANNEL,
            live = details.roomId in shellCalls.live,
            joined = currentCall?.roomId == details.roomId,
            chosen = prefs.callLayouts[roomKey(details.roomId)],
            chatAsked = callPane.chatAsked,
        )
    }
    // Beside a call the panel floats over the chat, never a third column. A Wide window always has room for both.
    val panelDocked = docked && callRoom?.viewed != true
    // Side panel visibility: a manual toggle wins, but it resets whenever the window enters or leaves
    // Wide (shrinking hides the panel, growing shows it docked), and as a call's view comes and goes.
    var rightOverride by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(panelDocked) { rightOverride = null }
    // A stacked chat opens without its panel, which would cover it on a Compact window.
    LaunchedEffect(selected) { if (stacked) rightOverride = null }
    var panel by remember(selected) { mutableStateOf(SidePanelKind.Members) }
    // The account's own room has no member to list, so that panel never opens there.
    val ownRoom = selectedItem?.details?.type == RoomType.SELF
    val showRight = (rightOverride ?: panelDocked) && !(ownRoom && panel == SidePanelKind.Members)
    var jump by remember(selected) { mutableStateOf<MessageJump?>(null) }
    LaunchedEffect(jump) { if (jump != null) callPane.chatAsked = true }
    val closePanel = { rightOverride = false }

    // A header button opens its panel, or closes it when it is already the one showing.
    fun togglePanel(kind: SidePanelKind) {
        if (showRight && panel == kind) {
            closePanel()
        } else {
            panel = kind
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
                rightOverride = !compact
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
        adjacentRoom(navigableRooms(destination, spaces, items, spacesView.revealed), selected, step)?.let(::select)
    }

    fun runShortcut(shortcut: ShellShortcut) {
        when (shortcut) {
            ShellShortcut.QuickSwitcher -> dialog = ShellDialog.QuickSwitcher
            ShellShortcut.NewRoom -> if (!readOnly) dialog = ShellDialog.CreateRoom
            ShellShortcut.Settings -> dialog = ShellDialog.Settings
            ShellShortcut.PreviousRoom -> openAdjacentRoom(-1)
            ShellShortcut.NextRoom -> openAdjacentRoom(1)
            ShellShortcut.MarkAllRead -> {
                val rooms = unread.orEmpty().keys
                scope.launch { rooms.forEach { runGuarded { runtime.messaging.markRead(it) } } }
            }
        }
    }

    // The room whose chat shows, with its marks: beside the room list when Expanded or Wide, stacked over it otherwise.
    val chatItem = selectedItem?.takeIf { destination != RailDestination.Friends && marks != null }
    // Back walks the stacked shell outwards: the panel over the chat, the chat, the Compact inbox, then Friends.
    // Overlays and dialogs take it before the shell; wider windows leave it (Esc on the desktop) to them.
    val back: (() -> Unit)? = when {
        !stacked -> null
        chatItem != null && showRight -> closePanel
        chatItem != null -> ({ select(null) })
        compact && inboxOpen -> ({ inboxOpen = false })
        destination == RailDestination.Friends -> ({ openDestination(RailDestination.Home) })
        else -> null
    }
    BackPressHandler(enabled = back != null) { back?.invoke() }

    // Expanded and Wide: the rail and room list have fixed widths and the chat takes the rest; the side panel is
    // docked when Wide and floats over the chat otherwise. Medium: the rail beside one pane, the room list or the
    // chat stacked over it, the panel floating. Compact: one pane between a top bar and a bottom navigation bar, the
    // rail in a drawer, the members and profiles in a sheet and the other panels over the chat. Overlays are siblings
    // below, so they never push the row.
    // Previews and input fields show references by name: the shell knows every account and room.
    CompositionLocalProvider(
        LocalReferenceNames provides referenceNames,
        LocalReadOnly provides readOnly,
        LocalAccountActions provides accountActions,
    ) {
        BoxWithConstraints(
            modifier.fillMaxSize().background(colors.bgApp)
                .onPreviewKeyEvent { event ->
                    // Never consumed: the key still types where it would.
                    if (!pushToTalkHooked && event.key.keyCode == prefs.voice.pushToTalkKey) {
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
            var draggedPane by remember { mutableStateOf<Dp?>(null) }
            val roomPaneWidth =
                (draggedPane ?: prefs.appearance.sidebarWidth.dp).coerceIn(ROOM_PANE_MIN, ROOM_PANE_MAX)
            val dockedPanelMax = maxWidth - RAIL_WIDTH - roomPaneWidth - CHAT_MIN_WIDTH
            val overlaidPanelMax = maxWidth - RAIL_WIDTH

            val rightPanel: @Composable (RoomDetails, Modifier) -> Unit = { details, panelModifier ->
                // The threads of a room of the requests or the blocked list load their media on a click as well.
                val strangers = loadsMediaOnClick(selectedItem?.placement ?: RoomPlacement.MAIN)
                CompositionLocalProvider(LocalLoadMediaOnClick provides strangers) {
                when (panel) {
                    SidePanelKind.Members -> if (selectedSpace != null) {
                        SpaceMembersPanel(
                            members = selectedSpace.details.members,
                            roles = spaceRoles,
                            accounts = accountMap,
                            localId = localId,
                            onOpenProfile = ::openProfile,
                            onClose = closePanel,
                            modifier = panelModifier,
                        )
                    } else {
                        RightPanel(
                            details = details,
                            accounts = accountMap,
                            localId = localId,
                            onClose = closePanel,
                            onAddMembers = { dialog = ShellDialog.AddMembers(details.roomId) },
                            onOpenProfile = ::openProfile,
                            memberActions = memberActions(details.roomId),
                            onCopyRoomId = {
                                copyToClipboard(details.roomId.value.toString())
                                session.showToast(roomCopiedMsg, ToastKind.Success)
                            },
                            modifier = panelModifier,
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
                        modifier = panelModifier,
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
                            modifier = panelModifier,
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
                            onAuthorClick = ::openProfile,
                            onRoomRef = ::select,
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
            }
            // The call this device is in, above the user panel (the bottom navigation bar when Compact).
            val callBar: (@Composable () -> Unit)? = currentCall?.takeIf { voice }?.let { call ->
                {
                    CallBar(
                        roomTitle = allItems.firstOrNull { it.details.roomId == call.roomId }?.title ?: "",
                        call = call,
                        onOpenRoom = ::openCall,
                        onMute = calls::toggleMute,
                        onDeafen = calls::toggleDeafen,
                        onCamera = if (videoCalls) calls::toggleCamera else null,
                        onLeave = calls::leave,
                        screens = shellCalls.screens,
                        outputControl = shellCalls.outputControl,
                    )
                }
            }
            val inboxRooms = InboxRoomsState(allItems, localId, availability) {
                inboxOpen = false
                select(it)
            }
            // The Home room list, or the open space's rooms.
            val roomList: @Composable (Modifier) -> Unit = { listModifier ->
                if (openSpace != null) {
                    SpacePane(
                        space = openSpace,
                        selectedId = selected,
                        liveCallRooms = if (voice) shellCalls.live.keys else emptySet(),
                        busy = spacesBusy,
                        state = spacesView,
                        actions = SpacePaneActions(
                            onSelect = ::select,
                            onOpenProfile = { dialog = ShellDialog.SpaceProfile(it) },
                            onInvite = { dialog = ShellDialog.InviteToSpace(it) },
                            onLeave = { dialog = ShellDialog.LeaveSpace(it) },
                            onNewRoom = { dialog = ShellDialog.CreateSpaceRoom(it) },
                            onSetMuted = accountSettings::setMuted,
                            onSetHidden = accountSettings::setHidden,
                            onPlaceRoom = { roomId, slot, onSettled ->
                                spacesController.placeRoom(openSpace, roomId, slot, onSettled)
                            },
                            onMoveToCategory = { dialog = ShellDialog.MoveToCategory(openSpace.details.spaceId, it) },
                            onRenameCategory = { dialog = ShellDialog.RenameCategory(openSpace.details.spaceId, it) },
                            onSetArchived = { roomId, archived ->
                                spacesController.setRoomArchived(openSpace.details.spaceId, roomId, archived)
                            },
                        ),
                        modifier = listModifier,
                    )
                } else {
                    RoomList(
                        view = roomListView,
                        onView = { roomListView = it },
                        entries = roomListEntries,
                        items = remember(allItems, roomListView) { listedIn(allItems, roomListView) },
                        archived = remember(allItems) { listedIn(allItems, RoomListView.ARCHIVED) },
                        archivedOpen = archivedOpen,
                        onToggleArchived = { archivedOpen = !archivedOpen },
                        selectedId = selected,
                        localId = localId,
                        availability = availability,
                        onSelect = ::select,
                        actions = RoomListActions(
                            onSetPinned = accountSettings::setPinned,
                            onSetMuted = accountSettings::setMuted,
                            onArchive = ::archiveRoom,
                            onUnarchive = { accountSettings.setHidden(it, false) },
                            onLeave = { dialog = ShellDialog.LeaveRoom(it) },
                        ),
                        onNewRoom = { dialog = ShellDialog.CreateRoom },
                        onFind = { dialog = ShellDialog.QuickSwitcher },
                        modifier = listModifier,
                        liveCallRooms = if (voice) shellCalls.live.keys else emptySet(),
                    )
                }
            }
            val friendsPage: @Composable (Modifier) -> Unit = { pageModifier ->
                FriendsHome(
                    listing = friendsListing,
                    accounts = accounts,
                    actions = accountActions,
                    modifier = pageModifier,
                )
            }
            val rail: @Composable () -> Unit = {
                Rail(
                    destination = destination,
                    spaces = spaces,
                    rail = rail,
                    openFolders = prefs.openFolders,
                    spaceActions = spaceActions,
                    onHome = { openDestination(RailDestination.Home) },
                    inboxOpen = inboxOpen,
                    inboxBadge = inboxBadgeCount(offers, allItems, prefs.notifications.showMentionBadges),
                    friendsBadge = unseenRequests,
                    onFriends = { openDestination(RailDestination.Friends) },
                    onInbox = { inboxOpen = !inboxOpen },
                    onNewSpace = { dialog = ShellDialog.CreateSpace },
                    onSponsor = { dialog = ShellDialog.Sponsor },
                )
            }
            val leftPanes: @Composable (Modifier) -> Unit = { panesModifier ->
                LeftPanes(
                    rail = rail,
                    roomList = roomList,
                    local = local,
                    onSettings = { dialog = ShellDialog.Settings },
                    onEditProfile = { dialog = ShellDialog.EditProfile },
                    chosenStatus = chosenStatus,
                    onChooseStatus = accountSettings::setChosenStatus,
                    callBar = callBar,
                    modifier = panesModifier,
                )
            }
            val chatWidth = when (widthClass) {
                WidthClass.Compact -> maxWidth
                WidthClass.Medium -> maxWidth - RAIL_WIDTH
                WidthClass.Expanded, WidthClass.Wide -> maxWidth - RAIL_WIDTH - roomPaneWidth
            }
            val placement = if (callRoom == null || chatItem == null) {
                CallPlacement.NONE
            } else {
                callPlacement(callRoom, chatWidth.value)
            }
            val callViewed = placement == CallPlacement.SPLIT || placement == CallPlacement.FULL
            val videoAlone = shellCalls.focused != null && videoAlone(callPane.fullscreen, maxHeight)
            val callWhole = callViewed && (callPane.whole || videoAlone)
            // Another video that becomes large later does not start with the whole screen.
            LaunchedEffect(callPane, shellCalls.focused) { callPane.fullscreen = false }
            val ownCallViewed = callViewed && callRoom?.joined == true
            // Also after the system's window was closed over the call's view: this runs once the app is on screen again.
            LaunchedEffect(ownCallViewed, smallCall.closed) { if (ownCallViewed) smallCall.reopen() }
            WatchShownCameras(shellCalls, selected.takeIf { ownCallViewed && !inPicture }, smallCall)
            // [onBack] returns to the room list from a stacked chat. The marks are the selected room's.
            val chatAlone: @Composable (RoomListItem, MarkController, (() -> Unit)?) -> Unit = { item, roomMarks, onBack ->
                val roomId = item.details.roomId
                val roomType = item.details.type
                val callChat = !inSpace && item.details.rings
                val blockedAccount = item.details.directAccount
                    ?.takeIf { item.placement == RoomPlacement.BLOCKED && roomType == RoomType.DIRECT }
                CompositionLocalProvider(LocalLoadMediaOnClick provides loadsMediaOnClick(item.placement)) {
                ChatView(
                    runtime = runtime,
                    quotes = quotes,
                    roomId = roomId,
                    title = item.title,
                    memberTitled = item.memberTitled,
                    person = headerPerson(item.details, localId, availability),
                    localId = localId,
                    names = names,
                    nameColours = nameColours,
                    availability = availability,
                    maxBytes = runtime.messaging.maxTextMessageBytes,
                    keepCopyMaxBytes = prefs.files.keepCopyMaxBytes,
                    onError = { session.showToast(it, ToastKind.Error) },
                    onNotice = { session.showToast(it, ToastKind.Info) },
                    unread = unread.orEmpty()[roomId],
                    unreadCounted = unread != null,
                    inView = shellWatched && !overlayOpen && !callWhole && pendingOpen == null &&
                            !(compact && showRight) && chatSwipe.settled,
                    loadingNewest = roomId in loadingNewest,
                    unwakeable = item.details.type == RoomType.DIRECT && item.details.directAccount in unwakeable,
                    onRoomRef = ::select,
                    activePanel = panel.takeIf { showRight },
                    onOpenThreads = { togglePanel(SidePanelKind.Threads) },
                    onOpenThread = { root, name, anchor ->
                        threadsController?.openThread(root, name, anchor)
                        panel = SidePanelKind.Threads
                        rightOverride = true
                    },
                    onOpenPinned = { togglePanel(SidePanelKind.Pinned) },
                    onOpenMembers = if (ownRoom) null else ({ togglePanel(SidePanelKind.Members) }),
                    onOpenSearch = { togglePanel(SidePanelKind.Search) },
                    onLeave = if (canLeave(item.details, localId) && !readOnly) ({ dialog = ShellDialog.LeaveRoom(roomId) }) else null,
                    onCloseView = { select(null) },
                    onAuthorClick = ::openProfile,
                    jumpTo = jump,
                    chatPrefs = prefs.chat,
                    mentionMembers = mentionMembers,
                    roomRefs = roomRefs,
                    newerContent = item.details.hasNewerContent,
                    trailingOverlay = {
                        if (!panelDocked && !compact && showRight) {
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
                    marks = roomMarks,
                    access = access,
                    placement = item.placement,
                    blockedAccount = blockedAccount,
                    onUnblock = friendsController::unblock,
                    onMarkRead = { scope.launch { runGuarded { runtime.messaging.markRead(roomId) } } },
                    persistDraft = { text ->
                        session.prefsController.update { it.copy(drafts = it.drafts + (roomKey(roomId) to text)) }
                    },
                    share = shareFor?.takeIf { it.first == roomId }?.second,
                    onShareTaken = { shareFor = null },
                    callBar = callRoom?.takeIf { placement == CallPlacement.BAR }?.let { room ->
                        { RoomCallBar(shellCalls, item, room, onReturn = { callPane.chatAsked = false }) }
                    },
                    narrow = placement == CallPlacement.SPLIT,
                    onStartCall = if (voice && callChat && !readOnly && blockedAccount == null && currentCall?.roomId != roomId) {
                        { calls.join(roomId) }
                    } else {
                        null
                    },
                    callLines = voice && callChat,
                    callLive = roomId in shellCalls.live,
                    initialDraft = prefs.drafts[roomKey(roomId)] ?: "",
                    keepTray = { files -> if (files.isEmpty()) trays -= roomId else trays[roomId] = files },
                    initialTray = trays[roomId].orEmpty(),
                    modifier = Modifier.fillMaxSize(),
                    onBack = onBack,
                )
                }
            }
            val chat: @Composable (RoomListItem, MarkController, (() -> Unit)?) -> Unit = { item, roomMarks, onBack ->
                RoomWithCall(
                    placement = placement,
                    width = chatWidth,
                    state = callPane,
                    callWhole = callWhole,
                    call = { CallPane(shellCalls, item, callPane, placement, chatWidth, onBack, Modifier.fillMaxSize()) },
                    chat = { chatAlone(item, roomMarks, onBack) },
                )
            }
            Column(Modifier.fillMaxSize()) {
                TransportBanner(transportStatus, directLinkStatus)
                updateNotice?.let { UpdateBanner(it, updateController::install, updateController::restart, updateController::dismiss) }
                if (handingOver) HandoverBanner()
                NewcomerStatusBanner(
                    state = newcomerState,
                    readOnly = readOnly,
                    onShowCode = pendingInvite?.let { { showInvite = true } },
                    onCancel = { dialog = ShellDialog.ConfirmCancelOnboarding },
                )
                when (widthClass) {
                    WidthClass.Compact -> {
                        val covered = showRight && panel != SidePanelKind.Members
                        val chatEdge = chatItem != null && chatSwipe.mostlyChat && !callWhole && !covered
                        SystemBars(
                            top = if (chatEdge && !callViewed) colors.bgChat else colors.bgApp,
                            bottom = when {
                                chatEdge && placement != CallPlacement.FULL -> colors.bgChat
                                chatItem != null && chatSwipe.mostlyChat -> colors.bgApp
                                else -> colors.bgRaised
                            },
                        )
                        SwipedChat(
                            chatSwipe,
                            open = chatItem?.details?.roomId,
                            last = leftRooms[destination]?.takeIf { id ->
                                !inboxOpen && allItems.any { it.openable && it.details.roomId == id }
                            },
                            enabled = touchInput() && !showRight,
                            onOpen = ::select,
                            onLeave = { select(null) },
                            onMenu = { drawerOpen = true },
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            list = {
                                Column(Modifier.fillMaxSize()) {
                                    CompactTopBar(onMenu = { drawerOpen = true }, onFind = { dialog = ShellDialog.QuickSwitcher })
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        when {
                                            inboxOpen -> InboxPage(
                                                offers = offers,
                                                inviterNames = names,
                                                use24h = prefs.chat.timestamps24h,
                                                busy = spacesBusy,
                                                onAcceptOffer = spacesController::acceptOffer,
                                                onDismissOffer = spacesController::dismissOffer,
                                                rooms = inboxRooms,
                                                modifier = Modifier.fillMaxSize().background(colors.bgSurface),
                                            )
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
                                        friendsBadge = unseenRequests,
                                        inboxBadge = inboxBadgeCount(offers, allItems, prefs.notifications.showMentionBadges),
                                        selected = when {
                                            inboxOpen -> CompactTab.Inbox
                                            destination == RailDestination.Friends -> CompactTab.Friends
                                            else -> CompactTab.Chats
                                        },
                                        onSelect = { tab ->
                                            when (tab) {
                                                // Chats is the list last shown, Home's or a space's.
                                                CompactTab.Chats -> {
                                                    inboxOpen = false
                                                    if (destination == RailDestination.Friends) openDestination(RailDestination.Home)
                                                }

                                                CompactTab.Friends -> {
                                                    inboxOpen = false
                                                    openDestination(RailDestination.Friends)
                                                }

                                                CompactTab.Inbox -> inboxOpen = true
                                                CompactTab.You -> youOpen = true
                                            }
                                        },
                                    )
                                }
                            },
                            chat = {
                                if (chatItem != null && marks != null) chat(chatItem, marks) { select(null) }
                                // Search, threads and pinned messages cover the chat (swallowing its taps); members
                                // and profiles are a sheet.
                                if (chatItem != null && covered) {
                                    rightPanel(
                                        chatItem.details,
                                        Modifier.fillMaxSize().swallowTaps(),
                                    )
                                }
                            },
                        )
                    }

                    WidthClass.Medium -> Row(Modifier.weight(1f).fillMaxWidth()) {
                        val beside = Modifier.weight(1f).fillMaxHeight().paneOutline(corner = true)
                        if (destination == RailDestination.Friends) {
                            rail()
                            friendsPage(beside)
                        } else if (chatItem == null || marks == null) {
                            leftPanes(Modifier.weight(1f))
                        } else {
                            rail()
                            Box(beside) { chat(chatItem, marks) { select(null) } }
                        }
                    }

                    WidthClass.Expanded, WidthClass.Wide -> Row(Modifier.weight(1f).fillMaxWidth()) {
                        Box(Modifier.width(RAIL_WIDTH + roomPaneWidth).fillMaxHeight()) {
                            leftPanes(Modifier.fillMaxWidth())
                            PanelResizeHandle(
                                onDrag = { delta ->
                                    draggedPane = (roomPaneWidth + delta).coerceIn(ROOM_PANE_MIN, ROOM_PANE_MAX)
                                },
                                onDragStopped = {
                                    draggedPane?.let { width ->
                                        session.prefsController.update {
                                            it.copy(
                                                appearance = it.appearance.copy(sidebarWidth = width.value.roundToInt()),
                                            )
                                        }
                                    }
                                    draggedPane = null
                                },
                                modifier = Modifier.align(Alignment.CenterEnd),
                                background = Color.Transparent,
                            )
                        }
                        when (destination) {
                            // Friends opens where the chat goes, beside Home's room list, as on Discord.
                            RailDestination.Friends ->
                                friendsPage(Modifier.weight(1f).fillMaxHeight().paneOutline())

                            RailDestination.Home, is RailDestination.Space -> {
                                Box(Modifier.weight(1f).fillMaxHeight().paneOutline()) {
                                    if (chatItem == null || marks == null) {
                                        val newRoom = if (openSpace == null) {
                                            ShellDialog.CreateRoom
                                        } else {
                                            ShellDialog.CreateSpaceRoom(openSpace.details.spaceId)
                                                .takeIf { openSpace.canCreateRooms }
                                        }
                                        NoRoomSelected(
                                            recent = (openSpace?.rooms ?: items).recent(RECENT_ROOMS_SHOWN),
                                            localId = localId,
                                            availability = availability,
                                            onOpen = ::select,
                                            onFind = { dialog = ShellDialog.QuickSwitcher },
                                            onNewRoom = newRoom?.takeIf { !readOnly }?.let { { dialog = it } },
                                        )
                                    } else {
                                        chat(chatItem, marks, null)
                                    }
                                }
                                if (showRight && panelDocked && chatItem != null) {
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
                                        modifier = Modifier.paneOutline(),
                                    ) { rightPanel(chatItem.details, Modifier) }
                                }
                            }
                        }
                    }
                }
            }
            if (inboxOpen && !compact) {
                InboxPopout(
                    offers = offers,
                    inviterNames = names,
                    use24h = prefs.chat.timestamps24h,
                    busy = spacesBusy,
                    onAcceptOffer = spacesController::acceptOffer,
                    onDismissOffer = spacesController::dismissOffer,
                    rooms = inboxRooms,
                    onDismiss = { inboxOpen = false },
                )
            }
            if (compact && chatItem != null && showRight && panel == SidePanelKind.Members) {
                YapBottomSheet(onDismiss = closePanel) { rightPanel(chatItem.details, Modifier.fillMaxWidth()) }
            }
            if (callWhole && chatItem != null) {
                BackPressHandler {
                    when {
                        callPane.fullscreen -> callPane.fullscreen = false
                        callPane.whole -> callPane.whole = false
                        else -> shellCalls.focused?.let(calls::toggleFocus)
                    }
                }
                CallPane(
                    shellCalls, chatItem, callPane, placement, chatWidth, onBack = null,
                    Modifier.fillMaxSize().swallowTaps(),
                )
            }
            currentCall?.self?.takeIf { smallCall.video != null && !ownCallViewed && !inPicture }?.let { self ->
                SmallCallWindow(
                    video = { smallCall.Video(it) },
                    shape = smallCall.shape,
                    self = self,
                    actions = smallCall.actions,
                    spot = prefs.appearance.smallCallSpot,
                    onSpot = { spot ->
                        session.prefsController.update {
                            it.copy(appearance = it.appearance.copy(smallCallSpot = spot))
                        }
                    },
                )
            }
            PoppedOutStreams(shellCalls, prefs.appearance)
        }
        if (drawerOpen) {
            RailDrawer(
                destination = destination,
                inboxOpen = inboxOpen,
                inboxBadge = inboxBadgeCount(offers, allItems, prefs.notifications.showMentionBadges),
                friendsBadge = unseenRequests,
                rail = rail,
                openFolders = prefs.openFolders,
                spaces = spaces,
                spaceActions = spaceActions,
                onHome = {
                    inboxOpen = false
                    openDestination(RailDestination.Home)
                },
                onFriends = {
                    inboxOpen = false
                    openDestination(RailDestination.Friends)
                },
                onInbox = { inboxOpen = true },
                onSpace = {
                    inboxOpen = false
                    openDestination(RailDestination.Space(it))
                },
                onNewRoom = { dialog = ShellDialog.CreateRoom },
                onNewSpace = { dialog = ShellDialog.CreateSpace },
                onSponsor = { dialog = ShellDialog.Sponsor },
                onDismiss = { drawerOpen = false },
            )
        }
        if (youOpen) {
            YouSheet(
                local = local,
                onEditProfile = { dialog = ShellDialog.EditProfile },
                onSettings = { dialog = ShellDialog.Settings },
                chosenStatus = chosenStatus,
                onChooseStatus = accountSettings::setChosenStatus,
                onDismiss = { youOpen = false },
            )
        }

        val inviteBytes = pendingInvite
        if (showInvite && inviteBytes != null) {
            PendingInviteOverlay(
                inviteCode = remember(inviteBytes) { InviteCodec.encode(inviteBytes) },
                newcomerState = newcomerState,
                addressPublished = transportStatus == LocalTransportStatus.Online,
                onCancelOnboarding = { dialog = ShellDialog.ConfirmCancelOnboarding },
                onDismiss = { showInvite = false },
                onCopied = { session.showToast(inviteCopiedMsg, ToastKind.Success) },
            )
        }
        // Only a room on Main rings; a call elsewhere shows inside its room.
        val ringingRoom = if (voice) roomRingingHere(ringing, callToAnswer, allItems, ringsHere, local) else null
        if (ringingRoom != null) {
            val caller = shellCalls.live[ringingRoom]?.participants?.firstOrNull()?.account
            IncomingCallDialog(
                roomTitle = allItems.firstOrNull { it.details.roomId == ringingRoom }?.title ?: "",
                caller = caller?.let { names[it] } ?: unknownUser,
                callerId = caller,
                onAccept = { session.answerCall(ringingRoom) },
                onDecline = { calls.decline(ringingRoom) },
            )
        }
        ShellOverlays(
            dialog = dialog,
            onDialog = { dialog = it },
            session = session,
            runtime = runtime,
            members = members,
            memberActions = ::memberActions,
            friends = friendsController,
            accountSettings = accountSettings,
            updates = updateController,
            spacesController = spacesController,
            calls = calls,
            items = allItems,
            accounts = accounts,
            local = local,
            spaces = spaces,
            onOpenRoom = ::select,
            onRoomPutAway = ::putAway,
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
                select(roomId)
            },
            onCancelOnboardingConfirmed = cancelOnboarding,
        )
        pictureInPicture?.let {
            OfferPicture(
                it,
                inCall = currentCall != null,
                hasVideo = smallCall.video != null,
                shape = smallCall.shape,
                muted = currentCall?.self?.let(::unheard) == true,
                actions = smallCall.actions,
            )
        }
        if (inPicture) smallCall.Video(Modifier.fillMaxSize())
    }
}

/** The entries of the Main room list: requests and blocked rooms, by their number. */
private fun roomListEntries(items: List<RoomListItem>): List<RoomListEntry> {
    val requests = listedIn(items, RoomListView.REQUESTS)
    val blocked = listedIn(items, RoomListView.BLOCKED)
    return buildList {
        if (requests.isNotEmpty()) add(RoomListEntry(RoomListView.REQUESTS, requests.size))
        if (blocked.isNotEmpty()) add(RoomListEntry(RoomListView.BLOCKED, blocked.size))
    }
}

/** Whose picture leads the title of the room's chat. */
private fun headerPerson(
    details: RoomDetails,
    localId: AccountId?,
    availability: Map<AccountId, ShownStatus>,
): HeaderPerson? =
    if (details.type == RoomType.SELF) {
        localId?.let { HeaderPerson(it, status = null) }
    } else {
        details.directAccount?.let { id -> HeaderPerson(id, availability[id]) }
    }

/** The [count] rooms with the newest messages that can be opened from here. */
private fun List<RoomListItem>.recent(count: Int): List<RoomListItem> =
    filter { it.openable && !it.hidden && it.preview != null }
        .sortedByDescending { it.preview?.timestamp }
        .take(count)

/** A message to show once [roomId] is selected; [panel] is the side panel to keep open next to the chat. */
private class MessageToOpen(val roomId: RoomId, val item: MessageDisplayItem.Text, val panel: SidePanelKind?)
