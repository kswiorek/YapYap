package org.yapyap.gui.state

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.media.AudioApp
import org.yapyap.media.AudioOptions
import org.yapyap.media.DesktopAudio
import org.yapyap.media.Media
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MicTest
import org.yapyap.media.OpenResult
import org.yapyap.media.VideoCodec
import org.yapyap.media.VideoContent
import org.yapyap.media.VideoFormat
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSettings
import org.yapyap.media.VideoSubscription
import org.yapyap.media.VoiceGate
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.Bitrate

/** A [Media] that records what is opened, closed and set, and answers [open] and [openDesktopAudio] as told. */
class RecordingMedia : Media {
    override fun setDialingTone(on: Boolean) = Unit

    override val devices = MutableStateFlow<List<MediaDevice>>(emptyList())
    override val stalled = MutableStateFlow(false)
    val playoutDevices = mutableListOf<MediaDeviceId?>()

    /** Every source closed, in order. */
    val closed = mutableListOf<LocalSourceId>()

    /** What [open] answers, for the screen being shared or the camera turned on. */
    var screenResult: OpenResult = OpenResult.Failed

    /** Every device opened, in order. */
    val openedDevices = mutableListOf<MediaDeviceId>()

    /** Every format a device was opened at, in order. */
    val openedFormats = mutableListOf<VideoFormat>()

    /** The codecs the GPU encodes; set it to test the share dialog's warning. */
    var hardwareCodecs: Set<VideoCodec> = emptySet()

    /** Every video setting handed to the core, in order. */
    val videoSettings = mutableListOf<VideoSettings>()

    /** Every voice limit handed to the core, in order. */
    val voiceLimits = mutableListOf<Bitrate?>()

    /** What [openDesktopAudio] answers. */
    var soundResult: OpenResult = OpenResult.Failed

    /** Every desktop sound asked for, in order. */
    val desktopTargets = mutableListOf<DesktopAudio>()

    /** How often the microphone was asked for. */
    var micTests = 0
        private set

    override suspend fun micTest(audio: AudioOptions, gate: VoiceGate): MicTest? {
        micTests++
        return null
    }

    override suspend fun listScreens(): List<MediaDevice> = emptyList()

    override suspend fun listAudioApps(): List<AudioApp> = emptyList()

    /** What every device was opened for, in order. */
    val openedContents = mutableListOf<VideoContent>()

    override suspend fun open(device: MediaDeviceId, format: VideoFormat, content: VideoContent): OpenResult {
        openedDevices += device
        openedFormats += format
        openedContents += content
        return screenResult
    }

    override fun hardwareVideoCodecs(): Set<VideoCodec> = hardwareCodecs

    override fun setVideoSettings(settings: VideoSettings) {
        videoSettings += settings
    }

    /** Every input gain handed to the core, in order. */
    val inputGains = mutableListOf<Double>()

    override fun setInputGain(gain: Double) {
        inputGains += gain
    }

    override fun setVoiceLimit(limit: Bitrate?) {
        voiceLimits += limit
    }

    override suspend fun openDesktopAudio(target: DesktopAudio): OpenResult {
        desktopTargets += target
        return soundResult
    }

    override fun showVideo(source: LocalSourceId, frames: (VideoFrame) -> Unit): VideoSubscription? = null

    override fun showVideo(stream: RemoteStreamId, frames: (VideoFrame) -> Unit): VideoSubscription? = null

    override fun close(source: LocalSourceId) {
        closed += source
    }

    override fun setPlayoutDevice(device: MediaDeviceId?) {
        playoutDevices += device
    }
}
