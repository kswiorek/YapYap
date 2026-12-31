package org.yapyap.gui.screens.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.CommentDots
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Keyboard
import compose.icons.fontawesomeicons.solid.Laptop
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.Palette
import compose.icons.fontawesomeicons.solid.Server
import compose.icons.fontawesomeicons.solid.User
import compose.icons.fontawesomeicons.solid.Users
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.LocalRowSearch
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.NavColumn
import org.yapyap.gui.components.NavGroupLabel
import org.yapyap.gui.components.NavItem
import org.yapyap.gui.components.NavPane
import org.yapyap.gui.components.NavPanel
import org.yapyap.gui.components.NavSearchField
import org.yapyap.gui.components.OpenedRow
import org.yapyap.gui.components.RowSearch
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.files.FilesPane
import org.yapyap.gui.platform.LocalDesktopIntegration
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.AccountSettingsController
import org.yapyap.gui.state.UpdateController
import org.yapyap.gui.state.FLASH_DURATION
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_reset
import yapyap.composeapp.generated.resources.desc_close_settings
import yapyap.composeapp.generated.resources.settings_nav_account
import yapyap.composeapp.generated.resources.settings_nav_advanced
import yapyap.composeapp.generated.resources.settings_nav_app
import yapyap.composeapp.generated.resources.settings_nav_appearance
import yapyap.composeapp.generated.resources.settings_nav_chat
import yapyap.composeapp.generated.resources.settings_nav_desktop
import yapyap.composeapp.generated.resources.settings_nav_devices
import yapyap.composeapp.generated.resources.settings_nav_files
import yapyap.composeapp.generated.resources.settings_nav_keybinds
import yapyap.composeapp.generated.resources.settings_nav_members
import yapyap.composeapp.generated.resources.settings_nav_network
import yapyap.composeapp.generated.resources.settings_nav_notifications
import yapyap.composeapp.generated.resources.settings_nav_services
import yapyap.composeapp.generated.resources.settings_nav_voice
import yapyap.composeapp.generated.resources.settings_reset_title
import yapyap.composeapp.generated.resources.settings_reset_warning
import yapyap.composeapp.generated.resources.settings_search_hint
import yapyap.composeapp.generated.resources.settings_search_none
import yapyap.composeapp.generated.resources.settings_title

private enum class SectionGroup(val label: StringResource) {
    Account(Res.string.settings_nav_account),
    App(Res.string.settings_nav_app),
    Network(Res.string.settings_nav_network),
}

private enum class Section(val group: SectionGroup, val label: StringResource, val icon: ImageVector) {
    Account(SectionGroup.Account, Res.string.settings_nav_account, FontAwesomeIcons.Solid.User),
    Devices(SectionGroup.Account, Res.string.settings_nav_devices, FontAwesomeIcons.Solid.Desktop),
    Appearance(SectionGroup.App, Res.string.settings_nav_appearance, FontAwesomeIcons.Solid.Palette),
    Chat(SectionGroup.App, Res.string.settings_nav_chat, FontAwesomeIcons.Solid.CommentDots),
    Voice(SectionGroup.App, Res.string.settings_nav_voice, FontAwesomeIcons.Solid.Microphone),
    Files(SectionGroup.App, Res.string.settings_nav_files, FontAwesomeIcons.Solid.FolderOpen),
    Notifications(SectionGroup.App, Res.string.settings_nav_notifications, FontAwesomeIcons.Solid.Bell),
    Desktop(SectionGroup.App, Res.string.settings_nav_desktop, FontAwesomeIcons.Solid.Laptop),
    Keybinds(SectionGroup.App, Res.string.settings_nav_keybinds, FontAwesomeIcons.Solid.Keyboard),
    Members(SectionGroup.Network, Res.string.settings_nav_members, FontAwesomeIcons.Solid.Users),
    Services(SectionGroup.Network, Res.string.settings_nav_services, FontAwesomeIcons.Solid.Server),
    Advanced(SectionGroup.Network, Res.string.settings_nav_advanced, FontAwesomeIcons.Solid.Cog),
}

/** Devices, stored files and members are lists of their own: a search finds these sections by name only. */
private val SECTIONS_WITHOUT_ROWS = setOf(Section.Devices, Section.Files, Section.Members)

/**
 * The settings overlay. Wider windows show a nav column beside the pane; a Compact one shows the nav
 * list first and pushes the chosen pane, which its back button and a back event pop. The nav starts with a search, whose
 * results take the pane's place, or on a Compact window the list's. It is a full
 * screen on a Compact or short window and a centred panel otherwise, tracking the live window size.
 */
@Composable
fun SettingsModal(
    session: YapSession,
    runtime: OrchestratorRuntime,
    accountSettings: AccountSettingsController,
    updates: UpdateController,
    onClose: () -> Unit,
    /** Shows a message of a room, such as the one a stored file was sent with; the caller closes the modal. */
    onOpenMessage: (RoomId, MessageId) -> Unit,
) {
    var section by remember { mutableStateOf(Section.Account) }
    var pushed by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // Off once a section is chosen: a wide window then shows it, and the query stays in the field.
    var searching by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<OpenedRow?>(null) }
    val resultsScroll = rememberScrollState()
    val compact = LocalWidthClass.current == WidthClass.Compact
    val showsResults = query.isNotBlank() && (compact || searching)
    LaunchedEffect(query) { resultsScroll.scrollTo(0) }
    LaunchedEffect(opened) {
        if (opened == null) return@LaunchedEffect
        delay(FLASH_DURATION)
        opened = null
    }
    // Dialogs live at overlay level: the pane sits inside scrollable content, which has unbounded height.
    // Panes hand theirs to [overlay] through [SettingsDialog].
    var showReset by remember { mutableStateOf(false) }
    var resetTyped by remember { mutableStateOf("") }
    val overlay = remember { SettingsOverlayHost() }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val keyCapture = remember { KeyCapture(focusRequester) }
    fun open(chosen: Section, row: OpenedRow? = null) {
        section = chosen
        opened = row
        pushed = true
        searching = false
        // Away from the search field, so that a click on it is noticed as a new focus.
        focusRequester.requestFocus()
    }
    val content: @Composable (Section) -> Unit = {
        SectionContent(it, session, runtime, accountSettings, updates, onResetRequest = { showReset = true }, onOpenMessage)
    }
    val results: @Composable (Modifier) -> Unit = { resultsModifier ->
        SearchResults(query, resultsScroll, ::open, resultsModifier, content)
    }
    // Escape or a click outside while a key binding waits for its key cancels the wait, not the modal.
    ScrimOverlay(onDismiss = { if (!keyCapture.cancel()) onClose() }) {
        CompositionLocalProvider(LocalSettingsOverlay provides overlay, LocalKeyCapture provides keyCapture) {
            NavPanel(
                title = stringResource(Res.string.settings_title),
                paneTitle = stringResource(section.label),
                pushed = pushed,
                onBack = { pushed = false },
                onClose = onClose,
                closeDescription = stringResource(Res.string.desc_close_settings),
                modifier = Modifier.focusRequester(focusRequester)
                    .onPreviewKeyEvent(keyCapture::onPreviewKey)
                    .focusable(),
                nav = { navModifier ->
                    Column(navModifier.background(yapColors.bgApp)) {
                        NavSearchField(
                            query,
                            onQueryChange = {
                                query = it
                                searching = true
                            },
                            placeholder = stringResource(Res.string.settings_search_hint),
                            selected = showsResults,
                            onFocus = { searching = true },
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp),
                        )
                        if (compact && showsResults) {
                            results(Modifier.weight(1f).fillMaxWidth())
                        } else {
                            SettingsNav(section.takeUnless { showsResults }, { open(it) }, Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                },
                pane = { paneModifier ->
                    if (!compact && showsResults) {
                        results(paneModifier)
                    } else {
                        // Each section starts at its top.
                        key(section) {
                            NavPane(paneModifier, opened = opened) { content(section) }
                        }
                    }
                },
            )
            // Before the settings close, and not while a pushed section takes the event to come back here.
            BackPressHandler(enabled = compact && !pushed && query.isNotEmpty()) { query = "" }
            if (showReset) {
                ConfirmDialog(
                    title = stringResource(Res.string.settings_reset_title),
                    body = stringResource(Res.string.settings_reset_warning),
                    confirmLabel = stringResource(Res.string.common_reset),
                    onConfirm = {
                        showReset = false
                        session.resetAndReboot()
                    },
                    onCancel = { showReset = false },
                    requireTypedText = RESET_CONFIRM_TOKEN,
                    typedText = resetTyped,
                    onTypedTextChange = { resetTyped = it },
                )
            }
            overlay.dialog?.invoke()
        }
    }
}

/** The sections this device has. */
@Composable
private fun availableSections(): List<Section> {
    val capabilities = LocalCapabilities.current
    // Touch has no keyboard shortcuts.
    val touch = touchInput()
    val desktop = LocalDesktopIntegration.current
    return Section.entries.filter {
        when (it) {
            Section.Voice -> capabilities.voice
            Section.Keybinds -> !touch
            Section.Desktop -> desktop != null
            Section.Services -> capabilities.hostsServices
            Section.Account, Section.Devices, Section.Appearance, Section.Chat, Section.Files,
            Section.Notifications, Section.Members, Section.Advanced -> true
        }
    }
}

@Composable
private fun SettingsNav(selected: Section?, onSelect: (Section) -> Unit, modifier: Modifier = Modifier) {
    NavColumn(modifier) {
        availableSections().groupBy { it.group }.forEach { (group, sections) ->
            NavGroupLabel(stringResource(group.label))
            sections.forEach { NavItem(stringResource(it.label), it.icon, it == selected, { onSelect(it) }) }
        }
    }
}

/**
 * The rows [query] finds, under the names of their sections, and the sections whose own name it finds. The rows are the
 * sections' own, drawn by [content], and work here as they do there.
 */
@Composable
private fun SearchResults(
    query: String,
    scroll: ScrollState,
    onOpen: (Section, OpenedRow?) -> Unit,
    modifier: Modifier,
    content: @Composable (Section) -> Unit,
) {
    NavPane(modifier, scroll = scroll) {
        WithHeading(
            heading = { anyRow ->
                if (!anyRow) {
                    BasicText(
                        stringResource(Res.string.settings_search_none, query.trim()),
                        style = yapType.bodySm.copy(color = yapColors.textMuted),
                    )
                }
            },
        ) {
            availableSections().forEach { section ->
                key(section) {
                    val name = stringResource(section.label)
                    val search = remember(query, section) { RowSearch(query) { onOpen(section, it) } }
                    WithHeading(
                        heading = { anyRow ->
                            if (anyRow || search.finds(name)) {
                                NavItem(
                                    name,
                                    section.icon,
                                    selected = false,
                                    onClick = { onOpen(section, null) },
                                    // Its icon starts where the rows' texts do.
                                    modifier = Modifier.offset(x = (-12).dp),
                                )
                            }
                        },
                    ) {
                        if (section !in SECTIONS_WITHOUT_ROWS) {
                            CompositionLocalProvider(LocalRowSearch provides search) { content(section) }
                        }
                    }
                }
            }
        }
    }
}

/** [rows] under a [heading] that is told whether there are any, which only their height says. */
@Composable
private fun WithHeading(heading: @Composable (anyRow: Boolean) -> Unit, rows: @Composable () -> Unit) {
    SubcomposeLayout { constraints ->
        val below = subcompose("rows") { Column { rows() } }.map { it.measure(constraints) }
        val rowsHeight = below.sumOf { it.height }
        val above = subcompose("heading") { heading(rowsHeight > 0) }.map { it.measure(constraints) }
        val headingHeight = above.sumOf { it.height }
        layout(constraints.maxWidth, headingHeight + rowsHeight) {
            above.forEach { it.place(0, 0) }
            below.forEach { it.place(0, headingHeight) }
        }
    }
}

@Composable
private fun SectionContent(
    section: Section,
    session: YapSession,
    runtime: OrchestratorRuntime,
    accountSettings: AccountSettingsController,
    updates: UpdateController,
    onResetRequest: () -> Unit,
    onOpenMessage: (RoomId, MessageId) -> Unit,
) {
    when (section) {
        Section.Account -> AccountPane(runtime, accountSettings)
        Section.Devices -> DevicesPane(session, runtime)
        Section.Appearance -> AppearancePane(session)
        Section.Chat -> ChatPane(session)
        Section.Voice -> VoicePane(session, runtime)
        Section.Files -> FilesPane(session, runtime, onOpenMessage)
        Section.Notifications -> NotificationsPane(session, runtime)
        Section.Desktop -> LocalDesktopIntegration.current?.let { DesktopPane(session, it) }
        Section.Keybinds -> KeybindsPane()
        Section.Members -> MembersPane(session, runtime)
        Section.Services -> ServicesPane(session, runtime)
        Section.Advanced -> AdvancedPane(session, runtime, updates, onResetRequest)
    }
}
