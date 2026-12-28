package org.yapyap.media

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The chosen speaker and microphone on a real Linux sound server, read back with `pactl`. Opt-in: run with
 * `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`), on a server with two speakers and
 * two microphones at least; `pactl load-module module-null-sink sink_name=spare` adds a speaker, and with
 * `media.class=Audio/Source/Virtual` a microphone (PipeWire).
 */
class ChosenAudioDeviceIntegrationTest {
    private lateinit var native: JvmMediaNative

    @BeforeTest
    fun setUp() {
        native = JvmMediaNative(JvmMediaNative.audioModule(withSound = true), MediaConfig())
    }

    @AfterTest
    fun tearDown() {
        native.close()
    }

    /** Back and forth: the server puts a new stream where our last one was, as it connects it. */
    @Test
    fun setPlayoutDevice_eachSpeakerInTurn_callPlaysThere() = runBlocking {
        val speakers = listed(MediaDeviceKind.SPEAKER)
        repeat(4) {
            for (speaker in speakers) {
                native.setPlayoutDevice(speaker, active = true)
                assertStreamsOn(speaker, SPEAKERS)
            }
        }
    }

    @Test
    fun setPlayoutDevice_nullAfterAnother_returnsToTheDefault() = runBlocking {
        val default = MediaDeviceId("speaker:${pactl("get-default-sink").trim()}")
        native.setPlayoutDevice(listed(MediaDeviceKind.SPEAKER).first { it != default }, active = true)

        native.setPlayoutDevice(null, active = true)

        assertStreamsOn(default, SPEAKERS)
    }

    @Test
    fun setPlayoutDevice_beforePlayoutStarts_callPlaysThere() = runBlocking {
        val default = MediaDeviceId("speaker:${pactl("get-default-sink").trim()}")
        val speaker = listed(MediaDeviceKind.SPEAKER).first { it != default }

        native.setPlayoutDevice(speaker, active = false)
        native.audioModule.initPlayout()
        native.audioModule.startPlayout()

        assertStreamsOn(speaker, SPEAKERS)
    }

    @Test
    fun playTone_eachSpeakerInTurn_playsThere() = runBlocking {
        for (speaker in listed(MediaDeviceKind.SPEAKER)) {
            native.setPlayoutDevice(speaker, active = false)
            native.playTone(ShortArray(TONE_SAMPLE_RATE))
            assertStreamsOn(speaker, SPEAKERS)
        }
    }

    /** A tone just started has its module's thread asking for sound while it is let go. */
    @Test
    fun playTone_stoppedAsItStarts_survives() {
        repeat(40) {
            native.playTone(ShortArray(TONE_SAMPLE_RATE))
            Thread.sleep(it % 4L)
            native.playTone(null)
        }
    }

    @Test
    fun setRecordingDevice_eachMicrophoneInTurn_callRecordsThere() = runBlocking {
        val microphones = listed(MediaDeviceKind.MIC)
        repeat(4) {
            for (microphone in microphones) {
                native.setRecordingDevice(microphone, active = true)
                assertStreamsOn(microphone, MICROPHONES)
            }
        }
    }

    /** libwebrtc shuts the audio module down with the last connection, unless the native stack keeps one. */
    @Test
    fun openMic_afterTheLastConnectionClosed_opensOnTheChosenMicrophone() = runBlocking {
        val default = MediaDeviceId("mic:${pactl("get-default-source").trim()}")
        val microphone = listed(MediaDeviceKind.MIC).first { it != default }
        native.engine.createPeerConnection().close()

        native.setRecordingDevice(microphone, active = false)
        val track = native.openMic(AudioOptions()) {}
        native.audioModule.initRecording()
        native.audioModule.startRecording()

        assertStreamsOn(microphone, MICROPHONES)
        track.close()
    }

    @Test
    fun setPlayoutDevice_afterTheLastConnectionClosed_callPlaysThere() = runBlocking {
        val default = MediaDeviceId("speaker:${pactl("get-default-sink").trim()}")
        val speaker = listed(MediaDeviceKind.SPEAKER).first { it != default }
        native.engine.createPeerConnection().close()

        native.setPlayoutDevice(speaker, active = true)

        assertStreamsOn(speaker, SPEAKERS)
    }

    private suspend fun listed(kind: MediaDeviceKind): List<MediaDeviceId> {
        val devices = native.devices().first().filter { it.kind == kind }.map { it.id }
        check(devices.size > 1) { "This test needs two devices of kind $kind, and the sound server has $devices" }
        return devices
    }

    /** Our streams move a moment after they start, and stay. */
    private suspend fun assertStreamsOn(device: MediaDeviceId, side: Side) {
        val expected = setOf(device.value.substringAfter(':'))
        withTimeoutOrNull(3.seconds) { while (devicesInUse(side) != expected) delay(50.milliseconds) }
        delay(300.milliseconds)
        assertEquals(expected, devicesInUse(side))
    }

    /** The names of the devices that this process has streams on. */
    private fun devicesInUse(side: Side): Set<String> {
        val names = pactl("list", "short", side.devices).lines().filter { it.isNotBlank() }
            .associate { line -> line.split('\t').let { it[0] to it[1] } }
        return pactl("list", side.streams).split("\n\n")
            .filter { "application.process.id = \"${ProcessHandle.current().pid()}\"" in it }
            .mapNotNull { Regex("${side.field}: (\\d+)").find(it)?.groupValues?.get(1) }
            .map { names[it] ?: it }.toSet()
    }

    private fun pactl(vararg arguments: String): String {
        val process = ProcessBuilder("pactl", *arguments).apply { environment()["LC_ALL"] = "C" }.start()
        return process.inputStream.bufferedReader().readText()
    }

    private class Side(val devices: String, val streams: String, val field: String)

    private companion object {
        val SPEAKERS = Side("sinks", "sink-inputs", "Sink")
        val MICROPHONES = Side("sources", "source-outputs", "Source")
    }
}
