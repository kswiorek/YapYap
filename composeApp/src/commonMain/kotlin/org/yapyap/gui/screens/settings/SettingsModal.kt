package org.yapyap.gui.screens.settings

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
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
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.NavColumn
import org.yapyap.gui.components.NavGroupLabel
import org.yapyap.gui.components.NavItem
import org.yapyap.gui.components.NavPane
import org.yapyap.gui.components.NavPanel
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.files.FilesPane
import org.yapyap.gui.platform.LocalDesktopIntegration
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.AccountSettingsController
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

/**
 * The settings overlay. Wider windows show a nav column beside the pane; a Compact one shows the nav
 * list first and pushes the chosen pane, which its back button and a back event pop. It is a full
 * screen on a Compact or short window and a centred panel otherwise, tracking the live window size.
 */
@Composable
fun SettingsModal(
    session: YapSession,
    runtime: OrchestratorRuntime,
    accountSettings: AccountSettingsController,
    onClose: () -> Unit,
    /** Shows a message of a room, such as the one a stored file was sent with; the caller closes the modal. */
    onOpenMessage: (RoomId, MessageId) -> Unit,
) {
    var section by remember { mutableStateOf(Section.Account) }
    var pushed by remember { mutableStateOf(false) }
    // Dialogs live at overlay level: the pane sits inside scrollable content, which has unbounded height.
    // Panes hand theirs to [overlay] through [SettingsDialog].
    var showReset by remember { mutableStateOf(false) }
    var resetTyped by remember { mutableStateOf("") }
    val overlay = remember { SettingsOverlayHost() }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val keyCapture = remember { KeyCapture(focusRequester) }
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
                    SettingsNav(
                        selected = section,
                        onSelect = {
                            section = it
                            pushed = true
                        },
                        modifier = navModifier,
                    )
                },
                pane = { paneModifier ->
                    SettingsPane(
                        section,
                        session,
                        runtime,
                        accountSettings,
                        onResetRequest = { showReset = true },
                        onOpenMessage = onOpenMessage,
                        modifier = paneModifier,
                    )
                },
            )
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

@Composable
private fun SettingsNav(selected: Section, onSelect: (Section) -> Unit, modifier: Modifier = Modifier) {
    NavColumn(modifier) {
        val capabilities = LocalCapabilities.current
        // Touch has no keyboard shortcuts.
        val touch = touchInput()
        val desktop = LocalDesktopIntegration.current
        Section.entries.filter {
            when (it) {
                Section.Voice -> capabilities.voice
                Section.Keybinds -> !touch
                Section.Desktop -> desktop != null
                Section.Services -> capabilities.hostsServices
                Section.Account, Section.Devices, Section.Appearance, Section.Chat, Section.Files,
                Section.Notifications, Section.Members, Section.Advanced -> true
            }
        }
            .groupBy { it.group }
            .forEach { (group, sections) ->
                NavGroupLabel(stringResource(group.label))
                sections.forEach { NavItem(stringResource(it.label), it.icon, it == selected, { onSelect(it) }) }
            }
    }
}

@Composable
private fun SettingsPane(
    section: Section,
    session: YapSession,
    runtime: OrchestratorRuntime,
    accountSettings: AccountSettingsController,
    onResetRequest: () -> Unit,
    onOpenMessage: (RoomId, MessageId) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavPane(modifier) {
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
            Section.Advanced -> AdvancedPane(session, runtime, onResetRequest)
        }
    }
}
