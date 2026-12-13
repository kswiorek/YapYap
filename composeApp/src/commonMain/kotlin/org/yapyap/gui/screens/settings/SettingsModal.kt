package org.yapyap.gui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.ChevronLeft
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.CommentDots
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Keyboard
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.Palette
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.User
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.files.FilesPane
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_reset
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.desc_close_settings
import yapyap.composeapp.generated.resources.settings_nav_account
import yapyap.composeapp.generated.resources.settings_nav_advanced
import yapyap.composeapp.generated.resources.settings_nav_app
import yapyap.composeapp.generated.resources.settings_nav_appearance
import yapyap.composeapp.generated.resources.settings_nav_chat
import yapyap.composeapp.generated.resources.settings_nav_devices
import yapyap.composeapp.generated.resources.settings_nav_files
import yapyap.composeapp.generated.resources.settings_nav_keybinds
import yapyap.composeapp.generated.resources.settings_nav_members
import yapyap.composeapp.generated.resources.settings_nav_network
import yapyap.composeapp.generated.resources.settings_nav_notifications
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
    Keybinds(SectionGroup.App, Res.string.settings_nav_keybinds, FontAwesomeIcons.Solid.Keyboard),
    Members(SectionGroup.Network, Res.string.settings_nav_members, FontAwesomeIcons.Solid.Users),
    Advanced(SectionGroup.Network, Res.string.settings_nav_advanced, FontAwesomeIcons.Solid.Cog),
}

private val SHORT_HEIGHT = 600.dp
private val COMPACT_NAV_ROW = 48.dp

/**
 * The settings overlay. Wider windows show a nav column beside the pane; a Compact one shows the nav
 * list first and pushes the chosen pane, which its back button and a back event pop. It is a full
 * screen on a Compact or short window and a centred panel otherwise, tracking the live window size.
 */
@Composable
fun SettingsModal(
    session: YapSession,
    runtime: OrchestratorRuntime,
    onClose: () -> Unit,
    /** Shows a message of a room, such as the one a stored file was sent with; the caller closes the modal. */
    onOpenMessage: (RoomId, MessageId) -> Unit,
) {
    val colors = yapColors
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
    val compact = LocalWidthClass.current == WidthClass.Compact
    // Escape or a click outside while a key binding waits for its key cancels the wait, not the modal.
    ScrimOverlay(onDismiss = { if (!keyCapture.cancel()) onClose() }) {
        CompositionLocalProvider(LocalSettingsOverlay provides overlay, LocalKeyCapture provides keyCapture) {
            // After the scrim's own handler, so a pushed pane pops before the modal closes.
            BackPressHandler(enabled = compact && pushed) { pushed = false }
            BoxWithConstraints(
                Modifier.fillMaxSize()
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent(keyCapture::onPreviewKey)
                    .focusable(),
                contentAlignment = Alignment.Center,
            ) {
                val showingPane = !compact || pushed
                val panelModifier = if (compact || maxHeight < SHORT_HEIGHT) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.width((maxWidth - 80.dp).coerceIn(320.dp, 1400.dp))
                        .height((maxHeight - 80.dp).coerceIn(400.dp, 945.dp))
                        .clip(RoundedCornerShape(YapRadius.md))
                }
                Column(
                    panelModifier.background(colors.bgChat)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { },
                ) {
                    SettingsHeader(
                        title = stringResource(if (compact && pushed) section.label else Res.string.settings_title),
                        onBack = if (compact && pushed) ({ pushed = false }) else null,
                        onClose = onClose,
                    )
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        if (!compact || !pushed) {
                            SettingsNav(
                                selected = section,
                                onSelect = {
                                    section = it
                                    pushed = true
                                },
                                modifier = if (compact) Modifier.fillMaxSize() else Modifier.width(253.dp)
                                    .fillMaxHeight(),
                            )
                        }
                        if (showingPane) {
                            SettingsPane(
                                section,
                                session,
                                runtime,
                                onResetRequest = { showReset = true },
                                onOpenMessage = onOpenMessage,
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }
            }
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
private fun SettingsHeader(title: String, onBack: (() -> Unit)?, onClose: () -> Unit) {
    val colors = yapColors
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            YapIconButton(
                icon = FontAwesomeIcons.Solid.ChevronLeft,
                contentDescription = stringResource(Res.string.desc_back),
                onClick = onBack,
                tint = colors.textDefault,
            )
        }
        BasicText(
            title,
            style = yapType.headingXl.copy(color = colors.textStrong),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        YapIconButton(
            icon = FontAwesomeIcons.Solid.Times,
            contentDescription = stringResource(Res.string.desc_close_settings),
            onClick = onClose,
            tint = colors.textMuted,
        )
    }
}

@Composable
private fun SettingsNav(selected: Section, onSelect: (Section) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.background(yapColors.bgApp).verticalScroll(rememberScrollState()).padding(12.dp)) {
        val voiceAvailable = LocalCapabilities.current.voice
        // A Compact window lists the sections full screen, in touch-sized rows; touch has no keyboard shortcuts.
        val compact = LocalWidthClass.current == WidthClass.Compact
        val touch = touchInput()
        Section.entries.filter { (voiceAvailable || it != Section.Voice) && !(touch && it == Section.Keybinds) }
            .groupBy { it.group }
            .forEach { (group, sections) ->
                BasicText(
                    stringResource(group.label).uppercase(),
                    style = yapType.headingXs.copy(color = yapColors.textMuted),
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                )
                sections.forEach {
                    NavItem(stringResource(it.label), it.icon, it == selected, compact) { onSelect(it) }
                }
            }
    }
}

@Composable
private fun NavItem(text: String, icon: ImageVector, selected: Boolean, compact: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = if (compact) COMPACT_NAV_ROW else 0.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (selected) colors.modActive else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            null,
            Modifier.size(16.dp),
            if (selected) colors.textStrong else colors.iconMuted,
        )
        Spacer(Modifier.width(10.dp))
        BasicText(
            text,
            style = yapType.bodySmMedium.copy(color = if (selected) colors.textStrong else colors.textSubtle),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SettingsPane(
    section: Section,
    session: YapSession,
    runtime: OrchestratorRuntime,
    onResetRequest: () -> Unit,
    onOpenMessage: (RoomId, MessageId) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
        Column(Modifier.fillMaxWidth().widthIn(max = 740.dp)) {
            when (section) {
                Section.Account -> AccountPane(runtime)
                Section.Devices -> DevicesPane(session, runtime)
                Section.Appearance -> AppearancePane(session)
                Section.Chat -> ChatPane(session)
                Section.Voice -> VoicePane(session, runtime)
                Section.Files -> FilesPane(session, runtime, onOpenMessage)
                Section.Notifications -> NotificationsPane(session)
                Section.Keybinds -> KeybindsPane()
                Section.Members -> MembersPane(session, runtime)
                Section.Advanced -> AdvancedPane(session, runtime, onResetRequest)
            }
        }
    }
}
