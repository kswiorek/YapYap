package org.yapyap.gui.screens.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.VolumeUp
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.prefs.audioOptions
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.media.AudioOptions
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceKind
import org.yapyap.media.MicTest
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_nav_voice
import yapyap.composeapp.generated.resources.settings_voice_default
import yapyap.composeapp.generated.resources.settings_voice_echo
import yapyap.composeapp.generated.resources.settings_voice_echo_desc
import yapyap.composeapp.generated.resources.settings_voice_gain
import yapyap.composeapp.generated.resources.settings_voice_gain_desc
import yapyap.composeapp.generated.resources.settings_voice_input
import yapyap.composeapp.generated.resources.settings_voice_input_desc
import yapyap.composeapp.generated.resources.settings_voice_mic_test
import yapyap.composeapp.generated.resources.settings_voice_mic_test_desc
import yapyap.composeapp.generated.resources.settings_voice_mic_test_failed
import yapyap.composeapp.generated.resources.settings_voice_mic_test_playback
import yapyap.composeapp.generated.resources.settings_voice_mic_test_playback_desc
import yapyap.composeapp.generated.resources.settings_voice_mic_test_playback_unavailable
import yapyap.composeapp.generated.resources.settings_voice_mic_test_start
import yapyap.composeapp.generated.resources.settings_voice_mic_test_stop
import yapyap.composeapp.generated.resources.settings_voice_noise
import yapyap.composeapp.generated.resources.settings_voice_noise_desc
import yapyap.composeapp.generated.resources.settings_voice_not_connected
import yapyap.composeapp.generated.resources.settings_voice_output
import yapyap.composeapp.generated.resources.settings_voice_output_desc
import yapyap.composeapp.generated.resources.settings_voice_processing
import yapyap.composeapp.generated.resources.settings_voice_processing_note
import yapyap.composeapp.generated.resources.settings_voice_ptt
import yapyap.composeapp.generated.resources.settings_voice_ptt_desc
import yapyap.composeapp.generated.resources.settings_voice_ptt_key
import yapyap.composeapp.generated.resources.settings_voice_ptt_key_desc
import yapyap.composeapp.generated.resources.settings_voice_ptt_none
import yapyap.composeapp.generated.resources.settings_voice_ptt_press
import kotlin.math.sqrt

/** Microphone, speaker, audio processing and push-to-talk. Only writes [VoicePrefs]; the call applies them. */
@Composable
fun VoicePane(session: YapSession, runtime: OrchestratorRuntime) {
    val prefs by session.prefsController.prefs.collectAsState()
    val devices by runtime.media.devices.collectAsState()
    val voice = prefs.voice
    PaneTitle(stringResource(Res.string.settings_nav_voice))
    SettingsRow(stringResource(Res.string.settings_voice_input), stringResource(Res.string.settings_voice_input_desc)) {
        DevicePicker(MediaDeviceKind.MIC, devices, voice.inputDevice) { id ->
            updateVoice(session) { it.copy(inputDevice = id) }
        }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_output),
        stringResource(Res.string.settings_voice_output_desc)
    ) {
        DevicePicker(MediaDeviceKind.SPEAKER, devices, voice.outputDevice) { id ->
            updateVoice(session) { it.copy(outputDevice = id) }
        }
    }
    Spacer(Modifier.height(16.dp))
    MicTestSection(
        session,
        runtime,
        voice.audioOptions(),
    )
    Spacer(Modifier.height(16.dp))
    PaneTitle(stringResource(Res.string.settings_voice_processing))
    SettingsRow(stringResource(Res.string.settings_voice_echo), stringResource(Res.string.settings_voice_echo_desc)) {
        YapSwitch(voice.echoCancellation, { v -> updateVoice(session) { it.copy(echoCancellation = v) } })
    }
    SettingsRow(stringResource(Res.string.settings_voice_noise), stringResource(Res.string.settings_voice_noise_desc)) {
        YapSwitch(voice.noiseSuppression, { v -> updateVoice(session) { it.copy(noiseSuppression = v) } })
    }
    SettingsRow(stringResource(Res.string.settings_voice_gain), stringResource(Res.string.settings_voice_gain_desc)) {
        YapSwitch(voice.autoGainControl, { v -> updateVoice(session) { it.copy(autoGainControl = v) } })
    }
    BasicText(
        stringResource(Res.string.settings_voice_processing_note),
        style = yapType.bodySm.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 8.dp),
    )
    Spacer(Modifier.height(16.dp))
    SettingsRow(stringResource(Res.string.settings_voice_ptt), stringResource(Res.string.settings_voice_ptt_desc)) {
        YapSwitch(voice.pushToTalk, { v -> updateVoice(session) { it.copy(pushToTalk = v) } })
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_ptt_key),
        stringResource(Res.string.settings_voice_ptt_key_desc)
    ) {
        PushToTalkKeyButton(voice.pushToTalkKey) { code -> updateVoice(session) { it.copy(pushToTalkKey = code) } }
    }
}

/**
 * Mic test start/stop row. While running, the test is held by a LaunchedEffect keyed on the start flag and the audio
 * options, so a change of processing settings restarts it and leaving the pane or pressing Stop closes it.
 */
@Composable
private fun MicTestSection(session: YapSession, runtime: OrchestratorRuntime, audio: AudioOptions) {
    var wanted by remember { mutableStateOf(false) }
    var test by remember { mutableStateOf<MicTest?>(null) }
    LaunchedEffect(wanted, audio) {
        if (!wanted) return@LaunchedEffect
        val opened = runGuarded { runtime.media.micTest(audio) }.getOrNull()
        if (opened == null) {
            wanted = false
            session.showToast(getString(Res.string.settings_voice_mic_test_failed), ToastKind.Error)
            return@LaunchedEffect
        }
        test = opened
        try {
            awaitCancellation()
        } finally {
            opened.close()
            test = null
        }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_mic_test),
        stringResource(Res.string.settings_voice_mic_test_desc),
    ) {
        val label = if (wanted) {
            stringResource(Res.string.settings_voice_mic_test_stop)
        } else {
            stringResource(Res.string.settings_voice_mic_test_start)
        }
        YapButton(
            label,
            onClick = { wanted = !wanted },
            variant = YapButtonVariant.Secondary,
            compact = true,
        )
    }
    test?.let { running -> key(running) { MicTestMeter(running) } }
}

/** Live level meter and playback toggle for a running [MicTest]; playback starts off for each test. */
@Composable
private fun MicTestMeter(test: MicTest) {
    val level by test.level.collectAsState()
    val playbackAvailable by test.playbackAvailable.collectAsState()
    var playbackOn by remember { mutableStateOf(false) }
    val fill by animateFloatAsState(sqrt(level).coerceIn(0f, 1f))
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Box(
            Modifier.fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(YapRadius.xs))
                .background(yapColors.bgSurfaceHighest),
        ) {
            Box(Modifier.fillMaxWidth(fill).fillMaxHeight().background(yapColors.statusOnline))
        }
        val playbackDesc = if (playbackAvailable) {
            stringResource(Res.string.settings_voice_mic_test_playback_desc)
        } else {
            stringResource(Res.string.settings_voice_mic_test_playback_unavailable)
        }
        SettingsRow(stringResource(Res.string.settings_voice_mic_test_playback), playbackDesc) {
            YapSwitch(
                checked = playbackOn,
                onCheckedChange = { on ->
                    playbackOn = on
                    test.setPlayback(on)
                },
                enabled = playbackAvailable,
            )
        }
    }
}

private fun updateVoice(session: YapSession, change: (VoicePrefs) -> VoicePrefs) {
    session.prefsController.update { it.copy(voice = change(it.voice)) }
}

@Composable
private fun DevicePicker(
    kind: MediaDeviceKind,
    devices: List<MediaDevice>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val menuOffsetY = with(LocalDensity.current) { 32.dp.roundToPx() }
    val kindDevices = devices.filter { it.kind == kind }
    val kindIcon =
        if (kind == MediaDeviceKind.MIC) FontAwesomeIcons.Solid.Microphone else FontAwesomeIcons.Solid.VolumeUp
    val defaultLabel = stringResource(Res.string.settings_voice_default)
    val buttonText = if (selectedId == null) {
        defaultLabel
    } else {
        kindDevices.firstOrNull { it.id.value == selectedId }?.label
            ?: stringResource(Res.string.settings_voice_not_connected)
    }
    val items = buildList<ContextMenuItem?> {
        add(
            ContextMenuItem(
                icon = if (selectedId == null) FontAwesomeIcons.Solid.Check else kindIcon,
                label = defaultLabel,
                onClick = {
                    open = false
                    onSelect(null)
                },
            ),
        )
        kindDevices.forEach { device ->
            add(
                ContextMenuItem(
                    icon = if (device.id.value == selectedId) FontAwesomeIcons.Solid.Check else kindIcon,
                    label = device.label,
                    onClick = {
                        open = false
                        onSelect(device.id.value)
                    },
                ),
            )
        }
    }
    Box {
        YapButton(buttonText, onClick = { open = true }, variant = YapButtonVariant.Secondary, compact = true)
        if (open) {
            YapContextMenu(offset = IntOffset(0, menuOffsetY), items = items, onDismiss = { open = false })
        }
    }
}

@Composable
private fun PushToTalkKeyButton(keyCode: Long?, onKeyChange: (Long) -> Unit) {
    var capturing by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(capturing) {
        if (capturing) focusRequester.requestFocus()
    }
    val label = when {
        capturing -> stringResource(Res.string.settings_voice_ptt_press)
        keyCode == null -> stringResource(Res.string.settings_voice_ptt_none)
        else -> Key(keyCode).toString().removePrefix("Key: ")
    }
    Box(
        Modifier.focusRequester(focusRequester)
            .focusable()
            .onFocusChanged { if (!it.hasFocus) capturing = false }
            .onPreviewKeyEvent { event ->
                if (!capturing || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                capturing = false
                if (event.key != Key.Escape) onKeyChange(event.key.keyCode)
                true
            },
    ) {
        YapButton(label, onClick = { capturing = true }, variant = YapButtonVariant.Secondary, compact = true)
    }
}
