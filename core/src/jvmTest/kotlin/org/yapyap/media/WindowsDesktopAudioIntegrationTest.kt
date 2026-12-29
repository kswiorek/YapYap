package org.yapyap.media

import dev.onvoid.webrtc.media.MediaDevices
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.yapyap.config.DesktopOs
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Desktop sound of a real Windows 11 computer, played by a PowerShell of the test's own. Opt-in: run with
 * `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`), with a speaker connected.
 */
class WindowsDesktopAudioIntegrationTest {
    private val audio = WasapiDesktopAudio(MediaConfig())
    private val tone = File.createTempFile("tone", ".wav")
    private var player: ProcessHandle? = null

    @BeforeTest
    fun writeTone() {
        assumeTrue(DesktopOs.current == DesktopOs.WINDOWS)
        assumeTrue(MediaDevices.getAudioRenderDevices().isNotEmpty())
        val samples = ByteArray(SAMPLE_RATE * TONE_SECONDS * 2)
        for (i in 0 until samples.size / 2) {
            val sample = (sin(2 * PI * 440 * i / SAMPLE_RATE) * 0.3 * Short.MAX_VALUE).toInt()
            samples[2 * i] = sample.toByte()
            samples[2 * i + 1] = (sample shr 8).toByte()
        }
        val format = AudioFormat(SAMPLE_RATE.toFloat(), 16, 1, true, false)
        AudioInputStream(ByteArrayInputStream(samples), format, samples.size / 2L).use {
            AudioSystem.write(it, AudioFileFormat.Type.WAVE, tone)
        }
    }

    @AfterTest
    fun stopTone() {
        player?.destroyForcibly()
        player?.onExit()?.join()
        tone.delete()
    }

    @Test
    fun start_oneApp_capturesItsSound() {
        val process = ProcessBuilder("powershell", "-Command", playTone()).start().toHandle()
        player = process

        assertCaptures(DesktopAudio.App(AudioAppId(process.pid().toString())))
    }

    /** Started through WMI: what our own process starts belongs to its tree, which is left out. */
    @Test
    fun start_allButOurs_capturesAnotherProgram() {
        val command = "powershell -Command ${playTone()}".replace("'", "''")
        val create = "(Invoke-CimMethod Win32_Process -MethodName Create -Arguments @{CommandLine='$command'}).ProcessId"
        val pid = ProcessBuilder("powershell", "-Command", create).start().inputStream.bufferedReader().readText().trim()
        player = ProcessHandle.of(pid.toLong()).orElseThrow()

        assertCaptures(DesktopAudio.AllButOurs)
    }

    private fun playTone() = "(New-Object Media.SoundPlayer '${tone.path}').PlaySync()"

    private fun assertCaptures(target: DesktopAudio) {
        val peak = AtomicInteger()
        val capture = audio.start(target, ProcessHandle.current(), ended = {}) { block ->
            for (i in 0 until block.size - 1 step 2) {
                val sample = (block[i].toInt() and 0xFF) or (block[i + 1].toInt() shl 8)
                peak.accumulateAndGet(abs(sample), ::maxOf)
            }
        }
        capture.use {
            runBlocking { awaitUntil("the sound is captured", timeout = 15.seconds) { peak.get() > 1000 } }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val TONE_SECONDS = 20
    }
}
