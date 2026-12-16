package org.yapyap.gui.screens.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowRight
import compose.icons.fontawesomeicons.solid.Key
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.CenterColumn
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.PAGE_CONTENT_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapMark
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.onEnterConfirm
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.SetupController
import org.yapyap.gui.state.SetupUiState
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_continue
import yapyap.composeapp.generated.resources.setup_add_device_desc
import yapyap.composeapp.generated.resources.setup_add_device_title
import yapyap.composeapp.generated.resources.setup_app_name
import yapyap.composeapp.generated.resources.setup_device_hint
import yapyap.composeapp.generated.resources.setup_genesis_desc
import yapyap.composeapp.generated.resources.setup_genesis_title
import yapyap.composeapp.generated.resources.setup_key_hint
import yapyap.composeapp.generated.resources.setup_name_error
import yapyap.composeapp.generated.resources.setup_name_hint
import yapyap.composeapp.generated.resources.setup_new_account_desc
import yapyap.composeapp.generated.resources.setup_new_account_title
import yapyap.composeapp.generated.resources.setup_onion_hint
import yapyap.composeapp.generated.resources.setup_port_hint
import yapyap.composeapp.generated.resources.setup_recover_button
import yapyap.composeapp.generated.resources.setup_recover_desc
import yapyap.composeapp.generated.resources.setup_recover_title
import yapyap.composeapp.generated.resources.setup_tagline
import yapyap.composeapp.generated.resources.setup_working
import yapyap.composeapp.generated.resources.setup_working_tor
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private enum class Choice(val title: StringResource, val description: StringResource) {
    Genesis(Res.string.setup_genesis_title, Res.string.setup_genesis_desc),
    NewAccount(Res.string.setup_new_account_title, Res.string.setup_new_account_desc),
    AddDevice(Res.string.setup_add_device_title, Res.string.setup_add_device_desc),
    Recover(Res.string.setup_recover_title, Res.string.setup_recover_desc),
}

private val DISPLAY_NAME_LENGTH = 2..32
private const val DEFAULT_ONION_PORT = 80
private const val MAX_PORT_DIGITS = 5

/** After this long the first-run Tor bootstrap is the likely reason setup is still working. */
private const val TOR_HINT_AFTER_SECONDS = 20

@Composable
fun SetupScreen(session: YapSession) {
    val colors = yapColors
    val controller = remember(session) { SetupController(session.scope, session) }
    val uiState by controller.state.collectAsState()
    var choice by remember { mutableStateOf(Choice.Genesis) }

    CenterColumn {
        Column(Modifier.widthIn(max = PAGE_CONTENT_WIDTH).fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                YapMark(size = 28.dp)
                BasicText(
                    stringResource(Res.string.setup_app_name),
                    style = yapType.headingXxl.copy(color = colors.textStrong),
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
            BasicText(
                stringResource(Res.string.setup_tagline),
                style = yapType.bodySm.copy(color = colors.textMuted),
                modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
            )
            Choice.entries.forEach { entry ->
                ChoiceRow(
                    stringResource(entry.title),
                    stringResource(entry.description),
                    selected = choice == entry,
                ) { choice = entry }
            }
            Spacer(Modifier.height(16.dp))
            when (choice) {
                Choice.Genesis, Choice.NewAccount -> NameForm(
                    uiState = uiState,
                    onGo = { name ->
                        if (choice == Choice.Genesis) controller.genesis(name)
                        else controller.newAccount(name)
                    },
                )

                Choice.AddDevice -> {
                    YapButton(
                        stringResource(Res.string.common_continue),
                        onClick = { controller.addDevice() },
                        modifier = Modifier.fillMaxWidth()
                            .onEnterConfirm(enabled = uiState != SetupUiState.Working) { controller.addDevice() },
                        enabled = uiState != SetupUiState.Working,
                        icon = FontAwesomeIcons.Solid.ArrowRight,
                    )
                    (uiState as? SetupUiState.Error)?.let { InlineError(it.message) }
                }

                Choice.Recover -> RecoverForm(uiState) { key, device, onion, port ->
                    controller.recover(key, device, onion, port)
                }
            }
            if (uiState == SetupUiState.Working) WorkingIndicator()
        }
    }
}

@Composable
private fun ChoiceRow(title: String, desc: String, selected: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (selected) colors.modActive else colors.modMuted)
            .then(
                if (selected) Modifier.border(2.dp, colors.brand, RoundedCornerShape(YapRadius.sm))
                else Modifier,
            )
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column {
            BasicText(title, style = yapType.bodyMdMedium.copy(color = colors.textDefault))
            BasicText(desc, style = yapType.bodySm.copy(color = colors.textMuted))
        }
    }
}

@Composable
private fun NameForm(uiState: SetupUiState, onGo: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val valid = name.trim().length in DISPLAY_NAME_LENGTH
    fun go() {
        if (valid && uiState != SetupUiState.Working) onGo(name.trim())
    }
    Column(Modifier.fillMaxWidth().onEnterConfirm(enabled = valid) { go() }) {
        YapTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = stringResource(Res.string.setup_name_hint),
            isError = name.isNotEmpty() && !valid,
        )
        if (name.isNotEmpty() && !valid) InlineError(stringResource(Res.string.setup_name_error))
        Spacer(Modifier.height(12.dp))
        YapButton(
            stringResource(Res.string.common_continue),
            onClick = ::go,
            modifier = Modifier.fillMaxWidth(),
            enabled = valid && uiState != SetupUiState.Working,
            icon = FontAwesomeIcons.Solid.ArrowRight,
        )
        if (uiState is SetupUiState.Error) InlineError(uiState.message)
    }
}

@Composable
private fun RecoverForm(uiState: SetupUiState, onGo: (String, String, String, Int) -> Unit) {
    var key by remember { mutableStateOf("") }
    var device by remember { mutableStateOf("") }
    var onion by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(DEFAULT_ONION_PORT.toString()) }
    val valid = key.isNotBlank() && device.isNotBlank() && onion.isNotBlank() &&
            uiState != SetupUiState.Working

    fun go() {
        if (valid) onGo(key, device, onion, port.toIntOrNull() ?: DEFAULT_ONION_PORT)
    }
    Column(Modifier.fillMaxWidth().onEnterConfirm(enabled = valid) { go() }) {
        YapTextField(key, { key = it }, placeholder = stringResource(Res.string.setup_key_hint))
        Spacer(Modifier.height(8.dp))
        YapTextField(device, { device = it }, placeholder = stringResource(Res.string.setup_device_hint))
        Spacer(Modifier.height(8.dp))
        YapTextField(onion, { onion = it }, placeholder = stringResource(Res.string.setup_onion_hint))
        Spacer(Modifier.height(8.dp))
        YapTextField(
            port,
            { port = it.filter { c -> c.isDigit() }.take(MAX_PORT_DIGITS) },
            placeholder = stringResource(Res.string.setup_port_hint)
        )
        Spacer(Modifier.height(12.dp))
        YapButton(
            stringResource(Res.string.setup_recover_button),
            onClick = ::go,
            modifier = Modifier.fillMaxWidth(),
            enabled = valid,
            icon = FontAwesomeIcons.Solid.Key,
        )
        if (uiState is SetupUiState.Error) InlineError(uiState.message)
    }
}

@Composable
private fun WorkingIndicator() {
    val colors = yapColors
    var startedAt by remember { mutableStateOf<Long?>(null) }
    var now by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        startedAt = Clock.System.now().toEpochMilliseconds()
        while (true) {
            delay(1.seconds)
            now = Clock.System.now().toEpochMilliseconds()
        }
    }
    val elapsed = startedAt?.let { ((now - it) / 1000).coerceAtLeast(0) } ?: 0
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        BasicText(
            stringResource(Res.string.setup_working, elapsed),
            style = yapType.bodySm.copy(color = colors.textMuted),
        )
        if (elapsed > TOR_HINT_AFTER_SECONDS) {
            BasicText(
                stringResource(Res.string.setup_working_tor),
                style = yapType.bodyXs.copy(color = colors.textMuted),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}
