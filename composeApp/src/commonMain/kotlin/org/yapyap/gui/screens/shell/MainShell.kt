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
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.StubPage
import org.yapyap.gui.embeds.EmbedPreviews
import org.yapyap.gui.embeds.LocalEmbedPreviews
import org.yapyap.gui.embeds.embedHttpClient
import org.yapyap.gui.files.FilesController
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.yapImageLoader
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.screens.setup.Base64Encoder
import org.yapyap.gui.screens.setup.NewcomerStatusBanner
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.MessageNotifier
import org.yapyap.gui.state.ReadStateStore
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomMembersController
import org.yapyap.gui.state.RoomsController
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.LocalTransportStatus
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.stub_friends_body
import yapyap.composeapp.generated.resources.stub_friends_headline
import yapyap.composeapp.generated.resources.stub_friends_title
import yapyap.composeapp.generated.resources.toast_invite_copied
import yapyap.composeapp.generated.resources.toast_onboarding_cancel_failed
import yapyap.composeapp.generated.resources.toast_onboarding_cancelled
import yapyap.composeapp.generated.resources.toast_room_copied
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private val WIDE_BREAKPOINT = 1150.dp
private val ROOM_PANE_WIDTH = 300.dp
private const val RECENT_ROOMS_SHOWN = 3

/** The running app: provides the shell-wide file state and image loader, then draws the shell. */
@Composable
fun MainShell(
    session: YapSession,
    runtime: OrchestratorRuntime,
    transportStatus: LocalTransportStatus,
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
    CompositionLocalProvider(
        LocalFilesController provides filesController,
        LocalYapImageLoader provides imageLoader,
        LocalEmbedPreviews provides embedPreviews,
        LocalUiPreferences provides session.prefsController,
    ) {
        ShellContent(session, runtime, transportStatus, modifier)
    }
}

@Composable
private fun ShellContent(
    session: YapSession,
    runtime: OrchestratorRuntime,
    transportStatus: LocalTransportStatus,
    modifier: Modifier,
) {
    val colors = yapColors
    val scope = rememberCoroutineScope()
    val prefs by session.prefsController.prefs.collectAsState()
    val roomsController = remember(runtime) { RoomsController(scope, runtime, session.prefsController) }
    LaunchedEffect(roomsController) { roomsController.start() }
    val notifier = remember(runtime) { MessageNotifier(scope, runtime, session) }
    LaunchedEffect(notifier) { notifier.start() }
    val members = remember(runtime) {
        RoomMembersController(scope, runtime) { text, kind -> session.showToast(text, kind) }
    }
    val store = remember(session) { ReadStateStore(session) }
    val items by roomsController.items.collectAsState()
    val accounts by runtime.identity.accounts.collectAsState(initial = emptyList())
    val local by runtime.identity.localAccount.collectAsState(initial = null)
    val localId = local?.accountId
    val names = remember(accounts) { accounts.associate { it.accountId to it.displayName } }
    val availability = remember(accounts) { accounts.associate { it.accountId to it.availability.label } }
    val accountMap = remember(accounts) { accounts.associateBy { it.accountId } }

    var selectedId by remember { mutableStateOf<RoomId?>(null) }
    val selectedItem = remember(items, selectedId) { items.firstOrNull { it.details.roomId == selectedId } }
    val selected = selectedItem?.details?.roomId
    var destination by remember { mutableStateOf(RailDestination.Home) }
    var dialog by remember { mutableStateOf<ShellDialog?>(null) }
    // Member panel visibility: a manual toggle wins, but it resets whenever the window crosses
    // the wide/narrow breakpoint (shrinking hides the panel, growing shows it).
    var rightOverride by remember { mutableStateOf<Boolean?>(null) }
    // A username click in chat opens that account's profile in the panel.
    var profileId by remember(selected) { mutableStateOf<AccountId?>(null) }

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

    // Rail and room list have fixed widths, chat takes the rest; the member panel is docked when wide
    // and floats over the chat otherwise. Overlays are siblings below, so they never push the row.
    BoxWithConstraints(
        modifier.fillMaxSize().background(colors.bgApp)
            .onPreviewKeyEvent { event ->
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
        val rightPanel: @Composable (RoomDetails) -> Unit = { details ->
            RightPanel(
                details = details,
                accounts = accountMap,
                localId = localId,
                onClose = { rightOverride = false; profileId = null },
                focusAccountId = profileId,
                onAddMembers = { dialog = ShellDialog.AddMembers(details.roomId) },
                onManageMember = { dialog = ShellDialog.ManageMember(details.roomId, it) },
                onCopyRoomId = {
                    copyToClipboard(details.roomId.value.toString())
                    session.showToast(roomCopiedMsg, ToastKind.Success)
                },
            )
        }
        Column(Modifier.fillMaxSize()) {
            TransportBanner(transportStatus)
            NewcomerStatusBanner(
                state = newcomerState,
                onShowCode = pendingInvite?.let { { showInvite = true } },
                onCancel = { dialog = ShellDialog.ConfirmCancelOnboarding },
            )
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Rail(
                    destination = destination,
                    onHome = { destination = RailDestination.Home },
                    onFriends = { destination = RailDestination.Friends },
                    onSponsor = { dialog = ShellDialog.Sponsor },
                    onNewRoom = { dialog = ShellDialog.CreateRoom },
                )
                when (destination) {
                    RailDestination.Friends -> StubPage(
                        title = stringResource(Res.string.stub_friends_title),
                        headline = stringResource(Res.string.stub_friends_headline),
                        explanation = stringResource(Res.string.stub_friends_body),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )

                    RailDestination.Home -> {
                        RoomPane(
                            items = items,
                            selectedId = selected,
                            local = local,
                            availability = availability,
                            onSelect = { selectedId = it },
                            onNewRoom = { dialog = ShellDialog.CreateRoom },
                            onFind = { dialog = ShellDialog.QuickSwitcher },
                            onSettings = { dialog = ShellDialog.Settings },
                        )
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            if (selectedItem == null) {
                                NoRoomSelected(items.take(RECENT_ROOMS_SHOWN).map { it.title })
                            } else {
                                val roomId = selectedItem.details.roomId
                                ChatView(
                                    runtime = runtime,
                                    roomId = roomId,
                                    title = selectedItem.title,
                                    localId = localId,
                                    names = names,
                                    availability = availability,
                                    maxBytes = runtime.messaging.maxTextMessageBytes,
                                    keepCopyMaxBytes = prefs.files.keepCopyMaxBytes,
                                    onError = { session.showToast(it, ToastKind.Error) },
                                    onRoomRef = { selectedId = it },
                                    onOpenMembers = { profileId = null; rightOverride = !showRight },
                                    onLeave = { dialog = ShellDialog.LeaveRoom(roomId) },
                                    onCloseView = { selectedId = null },
                                    onAuthorClick = { profileId = it; rightOverride = true },
                                    chatPrefs = prefs.chat,
                                    trailingOverlay = {
                                        if (!wide && showRight) {
                                            Box(
                                                Modifier.align(Alignment.TopEnd).fillMaxHeight()
                                                    .padding(top = 8.dp, end = 8.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(colors.bgApp),
                                            ) { rightPanel(selectedItem.details) }
                                        }
                                    },
                                    onMarkRead = { store.markRead(roomId, Clock.System.now().toEpochMilliseconds()) },
                                    persistDraft = { store.saveDraft(roomId, it) },
                                    initialDraft = prefs.drafts[roomKey(roomId)] ?: "",
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        if (showRight && wide && selectedItem != null) rightPanel(selectedItem.details)
                    }
                }
            }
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
        onCancelOnboardingConfirmed = cancelOnboarding,
    )
}

/** The room list with the local user's panel pinned below it. */
@Composable
private fun RoomPane(
    items: List<RoomListItem>,
    selectedId: RoomId?,
    local: AccountView?,
    availability: Map<AccountId, AvailabilityLabel>,
    onSelect: (RoomId) -> Unit,
    onNewRoom: () -> Unit,
    onFind: () -> Unit,
    onSettings: () -> Unit,
) {
    val colors = yapColors
    Column(Modifier.width(ROOM_PANE_WIDTH).fillMaxHeight().background(colors.bgApp)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            RoomList(
                items = items,
                selectedId = selectedId,
                localId = local?.accountId,
                availability = availability,
                onSelect = onSelect,
                onNewRoom = onNewRoom,
                onFind = onFind,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        UserPanel(local, onSettings = onSettings)
    }
}
