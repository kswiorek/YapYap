package org.yapyap.gui.screens.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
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
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.Video
import compose.icons.fontawesomeicons.solid.VolumeUp
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.StreamFrameRateChips
import org.yapyap.gui.components.StreamResolutionChips
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
import org.yapyap.gui.media.show
import org.yapyap.gui.prefs.CameraQuality
import org.yapyap.gui.prefs.CodecChoice
import org.yapyap.gui.prefs.InputMode
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.prefs.audioOptions
import org.yapyap.gui.prefs.voiceGate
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
import org.yapyap.media.OpenResult
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.protocol.LocalSourceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_nav_voice
import yapyap.composeapp.generated.resources.settings_voice_camera
import yapyap.composeapp.generated.resources.settings_voice_camera_desc
import yapyap.composeapp.generated.resources.settings_voice_camera_failed
import yapyap.composeapp.generated.resources.settings_voice_camera_gone
import yapyap.composeapp.generated.resources.settings_voice_camera_none
import yapyap.composeapp.generated.resources.settings_voice_camera_quality
import yapyap.composeapp.generated.resources.settings_voice_camera_quality_desc
import yapyap.composeapp.generated.resources.settings_voice_advanced_video
import yapyap.composeapp.generated.resources.settings_voice_codec_auto
import yapyap.composeapp.generated.resources.settings_voice_codec_desc
import yapyap.composeapp.generated.resources.settings_voice_camera_codec
import yapyap.composeapp.generated.resources.settings_voice_screen_codec
import yapyap.composeapp.generated.resources.settings_voice_stream_quality
import yapyap.composeapp.generated.resources.settings_voice_stream_quality_desc
import yapyap.composeapp.generated.resources.settings_voice_upload_desc
import yapyap.composeapp.generated.resources.settings_voice_upload_limit
import yapyap.composeapp.generated.resources.settings_voice_upload_mbps
import yapyap.composeapp.generated.resources.settings_voice_upload_none
import yapyap.composeapp.generated.resources.settings_voice_camera_stop
import yapyap.composeapp.generated.resources.settings_voice_camera_test
import yapyap.composeapp.generated.resources.settings_voice_camera_test_desc
import yapyap.composeapp.generated.resources.settings_voice_camera_title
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
import yapyap.composeapp.generated.resources.settings_voice_ptt_key
import yapyap.composeapp.generated.resources.settings_voice_ptt_key_desc
import yapyap.composeapp.generated.resources.settings_voice_ptt_none
import yapyap.composeapp.generated.resources.settings_voice_ptt_press
import yapyap.composeapp.generated.resources.settings_voice_auto_sensitivity
import yapyap.composeapp.generated.resources.settings_voice_auto_sensitivity_desc
import yapyap.composeapp.generated.resources.settings_voice_input_mode
import yapyap.composeapp.generated.resources.settings_voice_input_mode_desc
import yapyap.composeapp.generated.resources.settings_voice_input_voice_activity
import yapyap.composeapp.generated.resources.settings_voice_sensitivity
import yapyap.composeapp.generated.resources.settings_voice_sensitivity_desc
import yapyap.composeapp.generated.resources.settings_voice_silence
import yapyap.composeapp.generated.resources.settings_voice_speech_detected
import yapyap.composeapp.generated.resources.settings_voice_stream_all
import yapyap.composeapp.generated.resources.settings_voice_stream_audio
import yapyap.composeapp.generated.resources.settings_voice_stream_audio_desc
import yapyap.composeapp.generated.resources.settings_voice_stream_off
import yapyap.composeapp.generated.resources.settings_voice_stream_one
import kotlin.math.sqrt

/** Microphone, speaker, camera, audio processing and push-to-talk. Only writes [VoicePrefs]; the call applies them. */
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
        voice.voiceGate(),
    )
    Spacer(Modifier.height(16.dp))
    PaneTitle(stringResource(Res.string.settings_voice_camera_title))
    SettingsRow(stringResource(Res.string.settings_voice_camera), stringResource(Res.string.settings_voice_camera_desc)) {
        DevicePicker(MediaDeviceKind.CAMERA, devices, voice.cameraDevice) { id ->
            updateVoice(session) { it.copy(cameraDevice = id) }
        }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_camera_quality),
        stringResource(Res.string.settings_voice_camera_quality_desc)
    ) {
        YapChipChoice(
            options = listOf("360p" to CameraQuality.SD, "720p" to CameraQuality.HD),
            selected = voice.cameraQuality,
            onSelect = { quality -> updateVoice(session) { it.copy(cameraQuality = quality) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_stream_audio),
        stringResource(Res.string.settings_voice_stream_audio_desc)
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_voice_stream_off) to StreamAudio.OFF,
                stringResource(Res.string.settings_voice_stream_all) to StreamAudio.ALL_EXCEPT_YAPYAP,
                stringResource(Res.string.settings_voice_stream_one) to StreamAudio.ONE_APP,
            ),
            selected = voice.streamAudio,
            onSelect = { mode -> updateVoice(session) { it.copy(streamAudio = mode) } },
        )
    }
    CameraTestSection(session, runtime, voice.cameraDevice, voice.cameraQuality)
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
    SettingsRow(
        stringResource(Res.string.settings_voice_input_mode),
        stringResource(Res.string.settings_voice_input_mode_desc),
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_voice_input_voice_activity) to InputMode.VOICE_ACTIVITY,
                stringResource(Res.string.settings_voice_ptt) to InputMode.PUSH_TO_TALK,
            ),
            selected = voice.inputMode,
            onSelect = { mode -> updateVoice(session) { it.copy(inputMode = mode) } },
        )
    }
    if (voice.inputMode == InputMode.PUSH_TO_TALK) {
        SettingsRow(
            stringResource(Res.string.settings_voice_ptt_key),
            stringResource(Res.string.settings_voice_ptt_key_desc)
        ) {
            PushToTalkKeyButton(voice.pushToTalkKey) { code -> updateVoice(session) { it.copy(pushToTalkKey = code) } }
        }
    } else {
        SettingsRow(
            stringResource(Res.string.settings_voice_auto_sensitivity),
            stringResource(Res.string.settings_voice_auto_sensitivity_desc),
        ) {
            YapSwitch(voice.voiceActivityAuto, { v -> updateVoice(session) { it.copy(voiceActivityAuto = v) } })
        }
        if (!voice.voiceActivityAuto) {
            SettingsRow(
                stringResource(Res.string.settings_voice_sensitivity),
                stringResource(Res.string.settings_voice_sensitivity_desc),
            ) {
                SensitivitySlider(voice.voiceActivitySensitivity) { value ->
                    updateVoice(session) { it.copy(voiceActivitySensitivity = value) }
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    PaneTitle(stringResource(Res.string.settings_voice_advanced_video))
    SettingsRow(
        stringResource(Res.string.settings_voice_camera_codec),
        stringResource(Res.string.settings_voice_codec_desc),
    ) {
        CodecChoices(voice.cameraCodec) { codec -> updateVoice(session) { it.copy(cameraCodec = codec) } }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_screen_codec),
        stringResource(Res.string.settings_voice_codec_desc),
    ) {
        CodecChoices(voice.screenCodec) { codec -> updateVoice(session) { it.copy(screenCodec = codec) } }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_upload_limit),
        stringResource(Res.string.settings_voice_upload_desc),
    ) {
        val limits = buildList<Pair<String, Int?>> {
            add(stringResource(Res.string.settings_voice_upload_none) to null)
            listOf(2, 4, 8, 16).forEach { mbps -> add(stringResource(Res.string.settings_voice_upload_mbps, mbps) to mbps) }
        }
        YapChipChoice(
            options = limits,
            selected = voice.uploadBudgetMbps,
            onSelect = { mbps -> updateVoice(session) { it.copy(uploadBudgetMbps = mbps) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_stream_quality),
        stringResource(Res.string.settings_voice_stream_quality_desc),
    ) {
        Column {
            StreamResolutionChips(
                voice.streamResolution,
                onSelect = { size -> updateVoice(session) { it.copy(streamResolution = size) } },
            )
            Spacer(Modifier.height(6.dp))
            StreamFrameRateChips(
                voice.streamFrameRate,
                onSelect = { fps -> updateVoice(session) { it.copy(streamFrameRate = fps) } },
            )
        }
    }
}

/** The codec choices for one kind of video: automatic (the GPU's), then the four codecs. */
@Composable
private fun CodecChoices(selected: CodecChoice, onSelect: (CodecChoice) -> Unit) {
    YapChipChoice(
        options = listOf(
            stringResource(Res.string.settings_voice_codec_auto) to CodecChoice.AUTO,
            "VP8" to CodecChoice.VP8,
            "VP9" to CodecChoice.VP9,
            "H.264" to CodecChoice.H264,
            "AV1" to CodecChoice.AV1,
        ),
        selected = selected,
        onSelect = onSelect,
    )
}

/**
 * Mic test start/stop row. While running, the test is held by a LaunchedEffect keyed on the start flag, the audio
 * options and the input gate, so a change of processing settings or input mode restarts it and leaving the pane or
 * pressing Stop closes it.
 */
@Composable
private fun MicTestSection(session: YapSession, runtime: OrchestratorRuntime, audio: AudioOptions, gate: VoiceGate) {
    var wanted by remember { mutableStateOf(false) }
    var test by remember { mutableStateOf<MicTest?>(null) }
    LaunchedEffect(wanted, audio, gate) {
        if (!wanted) return@LaunchedEffect
        val opened = runGuarded { runtime.media.micTest(audio, gate) }.getOrNull()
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

/** Live level meter, speech light and playback toggle for a running [MicTest]; playback starts off for each test. */
@Composable
private fun MicTestMeter(test: MicTest) {
    val level by test.level.collectAsState()
    val speaking by test.speaking.collectAsState()
    val playbackAvailable by test.playbackAvailable.collectAsState()
    var playbackOn by remember { mutableStateOf(false) }
    val fill by animateFloatAsState(sqrt(level).coerceIn(0f, 1f))
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.weight(1f)
                    .height(8.dp)
                    .clip(RoundedCornerShape(YapRadius.xs))
                    .background(yapColors.bgSurfaceHighest),
            ) {
                Box(Modifier.fillMaxWidth(fill).fillMaxHeight().background(yapColors.statusOnline))
            }
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier.size(8.dp)
                    .clip(CircleShape)
                    .background(if (speaking) yapColors.statusOnline else yapColors.textMuted),
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                stringResource(
                    if (speaking) Res.string.settings_voice_speech_detected else Res.string.settings_voice_silence,
                ),
                style = yapType.bodySm.copy(color = yapColors.textMuted),
            )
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

/**
 * Camera test start/stop row with a self-view below it. The camera is held by a LaunchedEffect keyed on the start flag,
 * the chosen camera and its quality, so changing either restarts the test and leaving the pane or pressing Stop closes it.
 */
@Composable
private fun CameraTestSection(session: YapSession, runtime: OrchestratorRuntime, cameraId: String?, quality: CameraQuality) {
    var wanted by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf<LocalSourceId?>(null) }
    LaunchedEffect(wanted, cameraId, quality) {
        if (!wanted) return@LaunchedEffect
        val cameras = runtime.media.devices.value.filter { it.kind == MediaDeviceKind.CAMERA }
        val device = cameras.firstOrNull { it.id.value == cameraId } ?: cameras.firstOrNull()
        if (device == null) {
            wanted = false
            session.showToast(getString(Res.string.settings_voice_camera_none), ToastKind.Error)
            return@LaunchedEffect
        }
        val result = runGuarded { runtime.media.open(device.id, quality.format) }.getOrElse { OpenResult.Failed }
        val opened = when (result) {
            is OpenResult.Opened -> result.source
            OpenResult.DeviceGone -> {
                wanted = false
                session.showToast(getString(Res.string.settings_voice_camera_gone), ToastKind.Error)
                return@LaunchedEffect
            }
            OpenResult.Failed -> {
                wanted = false
                session.showToast(getString(Res.string.settings_voice_camera_failed), ToastKind.Error)
                return@LaunchedEffect
            }
            // A camera has no system picker to dismiss.
            OpenResult.Cancelled -> {
                wanted = false
                return@LaunchedEffect
            }
        }
        source = opened
        try {
            awaitCancellation()
        } finally {
            runtime.media.close(opened)
            source = null
        }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_camera_test),
        stringResource(Res.string.settings_voice_camera_test_desc),
    ) {
        val label = if (wanted) {
            stringResource(Res.string.settings_voice_camera_stop)
        } else {
            stringResource(Res.string.settings_voice_camera_test)
        }
        YapButton(
            label,
            onClick = { wanted = !wanted },
            variant = YapButtonVariant.Secondary,
            compact = true,
        )
    }
    source?.let { running ->
        Box(
            Modifier.padding(top = 8.dp)
                .fillMaxWidth()
                .widthIn(max = 480.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(YapRadius.md))
                .background(Color.Black),
        ) {
            VideoView(Video.Local(running), runtime.media::show, mirrored = true, Modifier.fillMaxSize())
        }
    }
}

private fun updateVoice(session: YapSession, change: (VoicePrefs) -> VoicePrefs) {
    session.prefsController.update { it.copy(voice = change(it.voice)) }
}

/** Sensitivity 0 to 1, saved when the drag ends; the dragged value is held here until then, as the volume sliders do. */
@Composable
private fun SensitivitySlider(saved: Double, onSave: (Double) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(saved) { dragging = null }
    Slider(
        value = dragging ?: saved.toFloat(),
        onValueChange = { dragging = it },
        onValueChangeFinished = { dragging?.let { onSave(it.toDouble()) } },
        valueRange = 0f..1f,
        colors = SliderDefaults.colors(
            thumbColor = yapColors.brand,
            activeTrackColor = yapColors.brand,
            inactiveTrackColor = yapColors.borderNormal,
        ),
        modifier = Modifier.width(220.dp),
    )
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
    val kindIcon = when (kind) {
        MediaDeviceKind.MIC -> FontAwesomeIcons.Solid.Microphone
        MediaDeviceKind.SPEAKER -> FontAwesomeIcons.Solid.VolumeUp
        MediaDeviceKind.CAMERA -> FontAwesomeIcons.Solid.Video
        MediaDeviceKind.SCREEN, MediaDeviceKind.WINDOW -> FontAwesomeIcons.Solid.Desktop
    }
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
