package org.yapyap.gui.screens.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.Desktop
import compose.icons.fontawesomeicons.solid.Keyboard
import compose.icons.fontawesomeicons.solid.Microphone
import compose.icons.fontawesomeicons.solid.Play
import compose.icons.fontawesomeicons.solid.Stop
import compose.icons.fontawesomeicons.solid.Video
import compose.icons.fontawesomeicons.solid.VolumeUp
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.GainSlider
import org.yapyap.gui.components.LocalRowSearch
import org.yapyap.gui.components.OutsideSearch
import org.yapyap.gui.components.PAGE_CONTENT_WIDTH
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.StackedSettingsRow
import org.yapyap.gui.components.StreamFrameRateChips
import org.yapyap.gui.components.StreamPriorityChips
import org.yapyap.gui.components.StreamResolutionChips
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.readAsPercent
import org.yapyap.gui.components.rememberDraggedGain
import org.yapyap.gui.components.volumeSliderColors
import org.yapyap.gui.components.rememberDraggedValue
import org.yapyap.gui.media.Video
import org.yapyap.gui.media.VideoView
import org.yapyap.gui.platform.LocalPushToTalkHook
import org.yapyap.gui.platform.askCallPermissions
import org.yapyap.gui.platform.askCameraPermission
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.prefs.CameraQuality
import org.yapyap.gui.prefs.CodecChoice
import org.yapyap.gui.prefs.DATA_LIMITS
import org.yapyap.gui.prefs.InputMode
import org.yapyap.gui.prefs.MAX_INPUT_GAIN
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.gui.prefs.VOLUME_LIMITS
import org.yapyap.gui.prefs.VoiceData
import org.yapyap.gui.prefs.VoiceDetection
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.prefs.loudnessLevel
import org.yapyap.gui.prefs.loudnessPosition
import org.yapyap.gui.prefs.megabytesPerHour
import org.yapyap.gui.screens.shell.deviceLabel
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.CameraOpener
import org.yapyap.gui.state.OpenedCamera
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.media.AudioOptions
import org.yapyap.media.AutoGain
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceKind
import org.yapyap.media.MicTest
import org.yapyap.media.VideoFormat
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_share_frame_rate
import yapyap.composeapp.generated.resources.call_share_priority_desc
import yapyap.composeapp.generated.resources.call_share_resolution
import yapyap.composeapp.generated.resources.call_volume_percent
import yapyap.composeapp.generated.resources.settings_nav_voice
import yapyap.composeapp.generated.resources.settings_voice_advanced_video
import yapyap.composeapp.generated.resources.settings_voice_camera
import yapyap.composeapp.generated.resources.settings_voice_camera_codec
import yapyap.composeapp.generated.resources.settings_voice_camera_desc
import yapyap.composeapp.generated.resources.settings_voice_camera_quality
import yapyap.composeapp.generated.resources.settings_voice_camera_quality_desc
import yapyap.composeapp.generated.resources.settings_voice_camera_stop
import yapyap.composeapp.generated.resources.settings_voice_camera_test
import yapyap.composeapp.generated.resources.settings_voice_camera_test_desc
import yapyap.composeapp.generated.resources.settings_voice_camera_title
import yapyap.composeapp.generated.resources.settings_voice_codec_auto
import yapyap.composeapp.generated.resources.settings_voice_codec_desc
import yapyap.composeapp.generated.resources.settings_voice_data
import yapyap.composeapp.generated.resources.settings_voice_data_desc
import yapyap.composeapp.generated.resources.settings_voice_data_limit
import yapyap.composeapp.generated.resources.settings_voice_default
import yapyap.composeapp.generated.resources.settings_voice_detection
import yapyap.composeapp.generated.resources.settings_voice_detection_both
import yapyap.composeapp.generated.resources.settings_voice_detection_desc
import yapyap.composeapp.generated.resources.settings_voice_detection_loudness
import yapyap.composeapp.generated.resources.settings_voice_detection_voice
import yapyap.composeapp.generated.resources.settings_voice_echo
import yapyap.composeapp.generated.resources.settings_voice_echo_desc
import yapyap.composeapp.generated.resources.settings_voice_gain
import yapyap.composeapp.generated.resources.settings_voice_gain_desc
import yapyap.composeapp.generated.resources.settings_voice_gain_normal
import yapyap.composeapp.generated.resources.settings_voice_gain_off
import yapyap.composeapp.generated.resources.settings_voice_gain_strong
import yapyap.composeapp.generated.resources.settings_voice_gain_strong_desc
import yapyap.composeapp.generated.resources.settings_voice_input
import yapyap.composeapp.generated.resources.settings_voice_input_desc
import yapyap.composeapp.generated.resources.settings_voice_input_gain
import yapyap.composeapp.generated.resources.settings_voice_input_gain_desc
import yapyap.composeapp.generated.resources.settings_voice_input_mode
import yapyap.composeapp.generated.resources.settings_voice_input_mode_desc
import yapyap.composeapp.generated.resources.settings_voice_input_voice_activity
import yapyap.composeapp.generated.resources.settings_voice_loudness
import yapyap.composeapp.generated.resources.settings_voice_loudness_desc
import yapyap.composeapp.generated.resources.settings_voice_max_volume
import yapyap.composeapp.generated.resources.settings_voice_max_volume_desc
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
import yapyap.composeapp.generated.resources.settings_voice_ptt_accessibility
import yapyap.composeapp.generated.resources.settings_voice_ptt_key
import yapyap.composeapp.generated.resources.settings_voice_ptt_key_desc
import yapyap.composeapp.generated.resources.settings_voice_ptt_none
import yapyap.composeapp.generated.resources.settings_voice_ptt_press
import yapyap.composeapp.generated.resources.settings_voice_ptt_system
import yapyap.composeapp.generated.resources.settings_voice_ptt_system_change
import yapyap.composeapp.generated.resources.settings_voice_ptt_system_desc
import yapyap.composeapp.generated.resources.settings_voice_ptt_system_unknown
import yapyap.composeapp.generated.resources.settings_voice_quality
import yapyap.composeapp.generated.resources.settings_voice_quality_data
import yapyap.composeapp.generated.resources.settings_voice_quality_data_desc
import yapyap.composeapp.generated.resources.settings_voice_quality_data_limit
import yapyap.composeapp.generated.resources.settings_voice_quality_data_none
import yapyap.composeapp.generated.resources.settings_voice_quality_desc
import yapyap.composeapp.generated.resources.settings_voice_quality_frame_rate_desc
import yapyap.composeapp.generated.resources.settings_voice_quality_priority
import yapyap.composeapp.generated.resources.settings_voice_quality_resolution_desc
import yapyap.composeapp.generated.resources.settings_voice_screen_codec
import yapyap.composeapp.generated.resources.settings_voice_silence
import yapyap.composeapp.generated.resources.settings_voice_speech_detected
import yapyap.composeapp.generated.resources.settings_voice_stream_all
import yapyap.composeapp.generated.resources.settings_voice_stream_audio
import yapyap.composeapp.generated.resources.settings_voice_stream_audio_desc
import yapyap.composeapp.generated.resources.settings_voice_stream_off
import yapyap.composeapp.generated.resources.settings_voice_stream_one
import kotlin.math.roundToInt

/** Microphone, speaker, camera, audio processing and push-to-talk. Only writes [VoicePrefs]; the call applies them. */
@Composable
fun VoicePane(session: YapSession, runtime: OrchestratorRuntime) {
    val capabilities = LocalCapabilities.current
    val prefs by session.prefsController.prefs.collectAsState()
    val devices by runtime.media.devices.collectAsState()
    val voice = prefs.voice
    val searching = LocalRowSearch.current != null
    // One mic test serves the "Let's check" meter and, while voice activity checks loudness, the threshold slider's
    // live level, as Discord's settings show it. A search never opens the microphone.
    var testWanted by remember { mutableStateOf(false) }
    val test = rememberMicTest(
        runtime,
        voice.audioOptions(),
        voice.voiceGate(),
        run = !searching && (testWanted || voice.checksLoudness()),
    ) {
        if (testWanted) session.showToast(getString(Res.string.settings_voice_mic_test_failed), ToastKind.Error)
        testWanted = false
    }
    PaneTitle(stringResource(Res.string.settings_nav_voice))
    SettingsRow(stringResource(Res.string.settings_voice_input), stringResource(Res.string.settings_voice_input_desc)) {
        DevicePicker(MediaDeviceKind.MIC, devices, voice.inputDevice) { id ->
            updateVoice(session) { it.copy(inputDevice = id) }
        }
    }
    StackedSettingsRow(
        stringResource(Res.string.settings_voice_input_gain),
        stringResource(Res.string.settings_voice_input_gain_desc),
    ) {
        val gain = rememberDraggedGain(voice.inputGain, MAX_INPUT_GAIN) { value ->
            updateVoice(session) { it.copy(inputGain = value) }
        }
        PercentSlider(gain.percent) { GainSlider(gain, it) }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_output),
        stringResource(Res.string.settings_voice_output_desc)
    ) {
        DevicePicker(MediaDeviceKind.SPEAKER, devices, voice.outputDevice) { id ->
            updateVoice(session) { it.copy(outputDevice = id) }
        }
    }
    StackedSettingsRow(
        stringResource(Res.string.settings_voice_max_volume),
        stringResource(Res.string.settings_voice_max_volume_desc),
    ) {
        MaxVolumeSlider(voice.maxVolume) { max -> updateVoice(session) { it.withMaxVolume(max) } }
    }
    StackedSettingsRow(stringResource(Res.string.settings_voice_data), stringResource(Res.string.settings_voice_data_desc)) {
        YapChipChoice(
            options = VoiceData.entries.map { data ->
                stringResource(Res.string.settings_voice_data_limit, data.megabytesPerHour, data.kbps) to data
            },
            selected = voice.voiceData,
            onSelect = { data -> updateVoice(session) { it.copy(voiceData = data) } },
        )
    }
    OutsideSearch { Spacer(Modifier.height(16.dp)) }
    MicTestSection(testWanted, test.takeIf { testWanted }) { testWanted = !testWanted }
    // A platform without video offers no camera, screen share or video settings.
    if (capabilities.video) {
        PaneTitle(stringResource(Res.string.settings_voice_camera_title), Modifier.padding(top = 16.dp))
        SettingsRow(stringResource(Res.string.settings_voice_camera), stringResource(Res.string.settings_voice_camera_desc)) {
            DevicePicker(MediaDeviceKind.CAMERA, devices, voice.cameraDevice) { id ->
                updateVoice(session) { it.copy(cameraDevice = id) }
            }
        }
        SettingsRow(
            stringResource(Res.string.settings_voice_camera_quality),
            stringResource(Res.string.settings_voice_camera_quality_desc),
            stackOnCompact = true,
        ) {
            YapChipChoice(
                options = listOf("360p" to CameraQuality.SD, "720p" to CameraQuality.HD),
                selected = voice.cameraQuality,
                onSelect = { quality -> updateVoice(session) { it.copy(cameraQuality = quality) } },
            )
        }
        if (capabilities.screenShare && capabilities.desktopAudio) {
            SettingsRow(
                stringResource(Res.string.settings_voice_stream_audio),
                stringResource(Res.string.settings_voice_stream_audio_desc),
                stackOnCompact = true,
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
        }
        CameraTestSection(session, runtime, voice.cameraDevice, voice.cameraFormat())
        VideoQualitySection(session, voice, capabilities.screenShare)
    }
    PaneTitle(stringResource(Res.string.settings_voice_processing), Modifier.padding(top = 16.dp))
    SettingsRow(stringResource(Res.string.settings_voice_echo), stringResource(Res.string.settings_voice_echo_desc)) {
        YapSwitch(
            checked = voice.echoCancellation,
            onCheckedChange = { v -> updateVoice(session) { it.copy(echoCancellation = v) } },
            label = stringResource(Res.string.settings_voice_echo),
        )
    }
    SettingsRow(stringResource(Res.string.settings_voice_noise), stringResource(Res.string.settings_voice_noise_desc)) {
        YapSwitch(
            checked = voice.noiseSuppression,
            onCheckedChange = { v -> updateVoice(session) { it.copy(noiseSuppression = v) } },
            label = stringResource(Res.string.settings_voice_noise),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_gain),
        stringResource(
            if (capabilities.strongAutoGain) Res.string.settings_voice_gain_strong_desc else Res.string.settings_voice_gain_desc,
        ),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = listOfNotNull(
                stringResource(Res.string.settings_voice_gain_off) to AutoGain.OFF,
                stringResource(Res.string.settings_voice_gain_normal) to AutoGain.NORMAL,
                (stringResource(Res.string.settings_voice_gain_strong) to AutoGain.STRONG).takeIf { capabilities.strongAutoGain },
            ),
            selected = voice.autoGain(),
            onSelect = { gain -> updateVoice(session) { it.withAutoGain(gain) } },
        )
    }
    OutsideSearch {
        BasicText(
            stringResource(Res.string.settings_voice_processing_note),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    OutsideSearch { Spacer(Modifier.height(16.dp)) }
    // Push to talk holds a key: touch has none to hold, so it always uses voice activity.
    val touch = touchInput()
    if (!touch) {
        SettingsRow(
            stringResource(Res.string.settings_voice_input_mode),
            stringResource(Res.string.settings_voice_input_mode_desc),
            stackOnCompact = true,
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
    }
    if (!touch && voice.inputMode == InputMode.PUSH_TO_TALK) {
        SettingsRow(
            stringResource(Res.string.settings_voice_ptt_key),
            stringResource(Res.string.settings_voice_ptt_key_desc)
        ) {
            PushToTalkKeyButton(voice.pushToTalkKey) { code -> updateVoice(session) { it.copy(pushToTalkKey = code) } }
        }
        SystemPushToTalkRow(voice.pushToTalkKey)
        if (capabilities.pushToTalkNeedsAccessibility) {
            OutsideSearch {
                BasicText(
                    stringResource(Res.string.settings_voice_ptt_accessibility),
                    style = yapType.bodySm.copy(color = yapColors.textMuted),
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    } else if (capabilities.voiceDetection) {
        // Without the native detector (Android) the microphone sends whenever it is unmuted, so nothing to choose.
        SettingsRow(
            stringResource(Res.string.settings_voice_detection),
            stringResource(Res.string.settings_voice_detection_desc),
            stackOnCompact = true,
        ) {
            YapChipChoice(
                options = listOf(
                    stringResource(Res.string.settings_voice_detection_voice) to VoiceDetection.VOICE,
                    stringResource(Res.string.settings_voice_detection_loudness) to VoiceDetection.LOUDNESS,
                    stringResource(Res.string.settings_voice_detection_both) to VoiceDetection.BOTH,
                ),
                selected = voice.voiceDetection,
                onSelect = { detection -> updateVoice(session) { it.copy(voiceDetection = detection) } },
            )
        }
        if (voice.checksLoudness()) {
            SettingsRow(
                stringResource(Res.string.settings_voice_loudness),
                stringResource(Res.string.settings_voice_loudness_desc),
                needsItsPage = true,
            ) {
                LoudnessSlider(voice.loudnessThreshold, test) { value ->
                    updateVoice(session) { it.copy(loudnessThreshold = value) }
                }
            }
        }
    }
    if (capabilities.video || capabilities.screenShare) {
        PaneTitle(stringResource(Res.string.settings_voice_advanced_video), Modifier.padding(top = 16.dp))
        if (capabilities.video) {
            SettingsRow(
                stringResource(Res.string.settings_voice_camera_codec),
                stringResource(Res.string.settings_voice_codec_desc),
                stackOnCompact = true,
            ) {
                CodecChoices(voice.cameraCodec) { codec -> updateVoice(session) { it.copy(cameraCodec = codec) } }
            }
        }
        if (capabilities.screenShare) {
            SettingsRow(
                stringResource(Res.string.settings_voice_screen_codec),
                stringResource(Res.string.settings_voice_codec_desc),
                stackOnCompact = true,
            ) {
                CodecChoices(voice.screenCodec) { codec -> updateVoice(session) { it.copy(screenCodec = codec) } }
            }
        }
    }
}

/** The most this device sends and receives of any video: size, frame rate and data, and what its screen shares keep. */
@Composable
private fun VideoQualitySection(session: YapSession, voice: VoicePrefs, screenShare: Boolean) {
    PaneTitle(stringResource(Res.string.settings_voice_quality), Modifier.padding(top = 16.dp))
    OutsideSearch {
        BasicText(
            stringResource(Res.string.settings_voice_quality_desc),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
    SettingsRow(
        stringResource(Res.string.call_share_resolution),
        stringResource(Res.string.settings_voice_quality_resolution_desc),
        stackOnCompact = true,
    ) {
        StreamResolutionChips(
            voice.streamResolution,
            onSelect = { size -> updateVoice(session) { it.copy(streamResolution = size) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.call_share_frame_rate),
        stringResource(Res.string.settings_voice_quality_frame_rate_desc),
        stackOnCompact = true,
    ) {
        StreamFrameRateChips(
            voice.streamFrameRate,
            onSelect = { fps -> updateVoice(session) { it.copy(streamFrameRate = fps) } },
        )
    }
    StackedSettingsRow(
        stringResource(Res.string.settings_voice_quality_data),
        stringResource(Res.string.settings_voice_quality_data_desc),
    ) {
        YapChipChoice(
            options = DATA_LIMITS.map { mbps ->
                val shown = mbps.toString().removeSuffix(".0")
                stringResource(Res.string.settings_voice_quality_data_limit, megabytesPerHour(mbps), shown) to mbps
            } + (stringResource(Res.string.settings_voice_quality_data_none) to null),
            selected = voice.dataLimitMbps,
            onSelect = { mbps -> updateVoice(session) { it.copy(dataLimitMbps = mbps) } },
        )
    }
    if (screenShare) {
        SettingsRow(
            stringResource(Res.string.settings_voice_quality_priority),
            stringResource(Res.string.call_share_priority_desc),
            stackOnCompact = true,
        ) {
            StreamPriorityChips(
                voice.streamPriority,
                onSelect = { priority -> updateVoice(session) { it.copy(streamPriority = priority) } },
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
 * A mic test while [run]: held by a LaunchedEffect keyed on it, the audio options and the input gate, so a change of
 * processing settings or input mode restarts it and leaving the pane or [run] turning false closes it. [onFailed]
 * when the microphone would not open.
 */
@Composable
private fun rememberMicTest(
    runtime: OrchestratorRuntime,
    audio: AudioOptions,
    gate: VoiceGate,
    run: Boolean,
    onFailed: suspend () -> Unit,
): MicTest? {
    var test by remember { mutableStateOf<MicTest?>(null) }
    val failed by rememberUpdatedState(onFailed)
    LaunchedEffect(run, audio, gate) {
        if (!run) return@LaunchedEffect
        val opened = if (askCallPermissions()) runGuarded { runtime.media.micTest(audio, gate) }.getOrNull() else null
        if (opened == null) {
            failed()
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
    return test
}

/** Mic test start/stop row, and the meter of the running [test] while [wanted]. */
@Composable
private fun MicTestSection(wanted: Boolean, test: MicTest?, onToggle: () -> Unit) {
    SettingsRow(
        stringResource(Res.string.settings_voice_mic_test),
        stringResource(Res.string.settings_voice_mic_test_desc),
        needsItsPage = true,
    ) {
        val label = if (wanted) {
            stringResource(Res.string.settings_voice_mic_test_stop)
        } else {
            stringResource(Res.string.settings_voice_mic_test_start)
        }
        YapButton(
            label,
            onClick = onToggle,
            variant = YapButtonVariant.Secondary,
            compact = true,
            icon = if (wanted) FontAwesomeIcons.Solid.Stop else FontAwesomeIcons.Solid.Play,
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
    val fill by animateFloatAsState(loudnessPosition(level.toDouble()).toFloat())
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
                label = stringResource(Res.string.settings_voice_mic_test_playback),
            )
        }
    }
}

/**
 * Camera test start/stop row with a self-view below it. The camera is held by a LaunchedEffect keyed on the start flag,
 * the chosen camera and its format, so changing either restarts the test and leaving the pane or pressing Stop closes it.
 */
@Composable
private fun CameraTestSection(session: YapSession, runtime: OrchestratorRuntime, cameraId: String?, format: VideoFormat) {
    var wanted by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf<OpenedCamera?>(null) }
    val opener = remember(session, runtime) {
        CameraOpener(runtime.media, ::askCameraPermission) { session.showToast(it, ToastKind.Error) }
    }
    LaunchedEffect(wanted, cameraId, format) {
        if (!wanted) return@LaunchedEffect
        val opened = opener.open(cameraId, format)
        if (opened == null) {
            wanted = false
            return@LaunchedEffect
        }
        camera = opened
        try {
            awaitCancellation()
        } finally {
            runtime.media.close(opened.source)
            camera = null
        }
    }
    SettingsRow(
        stringResource(Res.string.settings_voice_camera_test),
        stringResource(Res.string.settings_voice_camera_test_desc),
        needsItsPage = true,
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
            icon = if (wanted) FontAwesomeIcons.Solid.Stop else FontAwesomeIcons.Solid.Video,
        )
    }
    camera?.let { running ->
        Box(
            Modifier.padding(top = 8.dp)
                .fillMaxWidth()
                .widthIn(max = PAGE_CONTENT_WIDTH)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(YapRadius.md))
                .background(Color.Black),
        ) {
            VideoView(
                Video.Local(running.source),
                { video, frames -> video.subscribe(runtime.media, frames) },
                running.mirrored,
                Modifier.fillMaxSize()
            )
        }
    }
}

private fun updateVoice(session: YapSession, change: (VoicePrefs) -> VoicePrefs) {
    session.prefsController.update { it.copy(voice = change(it.voice)) }
}

/** The most a volume can be set to, in whole steps of 100 %. */
@Composable
private fun MaxVolumeSlider(saved: Double, onSave: (Double) -> Unit) {
    val max = rememberDraggedValue(saved, onSave)
    val percent = (max.shown * 100).roundToInt()
    PercentSlider(percent) { modifier ->
        Slider(
            value = max.shown,
            onValueChange = max.drag,
            onValueChangeFinished = max.drop,
            valueRange = VOLUME_LIMITS.start.toFloat()..VOLUME_LIMITS.endInclusive.toFloat(),
            steps = (VOLUME_LIMITS.endInclusive - VOLUME_LIMITS.start).toInt() - 1,
            colors = volumeSliderColors(),
            modifier = modifier.readAsPercent(percent),
        )
    }
}

/** A setting's [slider] with its [percent] beside it. */
@Composable
private fun PercentSlider(percent: Int, slider: @Composable (Modifier) -> Unit) {
    Row(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        slider(Modifier.weight(1f))
        BasicText(
            stringResource(Res.string.call_volume_percent, percent),
            style = yapType.bodySmMedium.copy(color = yapColors.textDefault, textAlign = TextAlign.End),
            maxLines = 1,
            modifier = Modifier.width(64.dp),
        )
    }
}

/**
 * The loudness threshold as a slider position 0 to 1 ([loudnessLevel]), saved when the drag ends. Behind the thumb, [test]'s live level on the same scale: green while
 * the microphone would send (the gate's answer, or while dragging whether the level clears the dragged threshold).
 */
@Composable
private fun LoudnessSlider(saved: Double, test: MicTest?, onSave: (Double) -> Unit) {
    val threshold = rememberDraggedValue(saved, onSave)
    val level = test?.inputLevel?.collectAsState()?.value ?: 0f
    val speaking = test?.speaking?.collectAsState()?.value ?: false
    val fill by animateFloatAsState(loudnessPosition(level.toDouble()).toFloat())
    val sending = if (threshold.dragging) level >= loudnessLevel(threshold.shown.toDouble()) else speaking
    Box(Modifier.width(260.dp), contentAlignment = Alignment.Center) {
        // Inset by the thumb's radius, so the bar's ends line up with the thumb's.
        Box(
            Modifier.fillMaxWidth()
                .padding(horizontal = 10.dp)
                .height(8.dp)
                .clip(RoundedCornerShape(YapRadius.xs))
                .background(yapColors.bgSurfaceHighest),
        ) {
            Box(
                Modifier.fillMaxWidth(fill)
                    .fillMaxHeight()
                    .background(if (sending) yapColors.statusOnline else yapColors.textMuted),
            )
        }
        Slider(
            value = threshold.shown,
            onValueChange = threshold.drag,
            onValueChangeFinished = threshold.drop,
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = yapColors.brand,
                activeTrackColor = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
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
    val labels = kindDevices.associate { it.id to deviceLabel(it) }
    val buttonText = if (selectedId == null) {
        defaultLabel
    } else {
        kindDevices.firstOrNull { it.id.value == selectedId }?.let { labels.getValue(it.id) }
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
                    label = labels.getValue(device.id),
                    onClick = {
                        open = false
                        onSelect(device.id.value)
                    },
                ),
            )
        }
    }
    Box {
        YapButton(
            buttonText,
            onClick = { open = true },
            variant = YapButtonVariant.Secondary,
            compact = true,
            icon = kindIcon,
        )
        if (open) {
            YapContextMenu(offset = IntOffset(0, menuOffsetY), items = items, onDismiss = { open = false })
        }
    }
}

/**
 * Where the desktop, not our key, decides the push-to-talk key (Wayland's portal): the key it bound, and a button
 * to its own settings for it. Nothing elsewhere.
 */
@Composable
private fun SystemPushToTalkRow(keyCode: Long?) {
    val hook = LocalPushToTalkHook.current?.takeIf { it.configurable } ?: return
    val trigger by hook.systemTrigger.collectAsState()
    val scope = rememberCoroutineScope()
    SettingsRow(
        stringResource(Res.string.settings_voice_ptt_system),
        stringResource(Res.string.settings_voice_ptt_system_desc),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                trigger ?: stringResource(Res.string.settings_voice_ptt_system_unknown),
                style = yapType.bodySm.copy(color = yapColors.textMuted),
            )
            Spacer(Modifier.width(12.dp))
            YapButton(
                stringResource(Res.string.settings_voice_ptt_system_change),
                onClick = { scope.launch { hook.configure(keyCode) } },
                variant = YapButtonVariant.Secondary,
                compact = true,
                icon = FontAwesomeIcons.Solid.Cog,
            )
        }
    }
}

/**
 * The push-to-talk key: a click waits for the next key pressed ([LocalKeyCapture], the settings modal's), a second
 * click or Escape stops waiting. Leaving the pane stops it too.
 */
@Composable
private fun PushToTalkKeyButton(keyCode: Long?, onKeyChange: (Long) -> Unit) {
    val capture = LocalKeyCapture.current
    val owner = remember { Any() }
    DisposableEffect(capture) { onDispose { capture?.cancel(owner) } }
    val capturing = capture?.isWaiting(owner) == true
    val label = when {
        capturing -> stringResource(Res.string.settings_voice_ptt_press)
        keyCode == null -> stringResource(Res.string.settings_voice_ptt_none)
        else -> Key(keyCode).toString().removePrefix("Key: ")
    }
    YapButton(
        label,
        onClick = {
            when {
                capture == null -> Unit
                capturing -> capture.cancel(owner)
                else -> capture.start(owner) { key -> onKeyChange(key.keyCode) }
            }
        },
        variant = YapButtonVariant.Secondary,
        compact = true,
        icon = FontAwesomeIcons.Solid.Keyboard,
    )
}
