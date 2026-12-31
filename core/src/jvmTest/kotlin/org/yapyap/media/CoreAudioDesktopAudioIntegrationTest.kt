package org.yapyap.media

import com.sun.jna.NativeLibrary
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Core Audio tap against this Mac's own sound: `afplay` plays a tone, and the tap must hear it, unless it is
 * told to take another app. macOS must allow the terminal (or IDE) that runs it to record the system's audio (System
 * Settings, Privacy & Security): otherwise the tests are skipped, since the tap would wait for somebody to answer
 * macOS' question, which nobody does on a build machine.
 */
class CoreAudioDesktopAudioIntegrationTest {
    private val capture = CoreAudioDesktopAudio(MediaConfig())
    private val own = ProcessHandle.current()

    @Test
    fun start_allButOurs_hearsAnotherProcess() = whilePlaying {
        val (blocks, peak) = record(DesktopAudio.AllButOurs)
        assertTrue(blocks in 150..220, "2 s are about 200 blocks: $blocks")
        assertTrue(peak > 100, "The tone, not noise: $peak")
    }

    @Test
    fun start_oneApp_hearsIt() = whilePlaying { player ->
        val (blocks, peak) = record(DesktopAudio.App(AudioAppId(player.toString())))
        assertTrue(blocks in 150..220, "2 s are about 200 blocks: $blocks")
        assertTrue(peak > 100, "The tone, not noise: $peak")
    }

    @Test
    fun start_appThatPlaysNothing_isSilent() = whilePlaying {
        val (blocks, peak) = record(DesktopAudio.App(AudioAppId("1")))
        assertTrue(blocks in 150..220, "2 s are about 200 blocks: $blocks")
        assertEquals(0, peak)
    }

    private fun record(target: DesktopAudio): Pair<Int, Int> {
        val blocks = AtomicInteger()
        val peak = AtomicInteger()
        val running = capture.start(target, own, ended = {}) { block ->
            blocks.incrementAndGet()
            for (i in 0 until BLOCK_FRAMES * CHANNELS) {
                val sample = (block[2 * i].toInt() and 0xFF) or (block[2 * i + 1].toInt() shl 8)
                peak.accumulateAndGet(abs(sample), ::maxOf)
            }
        }
        running.use { Thread.sleep(2_000) }
        return blocks.get() to peak.get()
    }

    private fun whilePlaying(test: (player: Long) -> Unit) {
        assumeTrue("mac" in System.getProperty("os.name").lowercase() && CoreAudioDesktopAudio.available())
        assumeTrue("macOS doesn't let this terminal or IDE record the system's audio", mayRecordSystemAudio())
        val tone = File.createTempFile("tone", ".wav").apply { writeBytes(toneWav(seconds = 6)) }
        // In the background of a shell that ends at once: a child of ours would count as our own sound.
        val shell = ProcessBuilder("/bin/sh", "-c", "/usr/bin/afplay -v 0.1 '${tone.path}' >/dev/null 2>&1 & echo $!").start()
        val player = shell.inputStream.bufferedReader().readLine().trim().toLong()
        shell.waitFor()
        try {
            Thread.sleep(700)
            test(player)
        } finally {
            ProcessHandle.of(player).ifPresent { it.destroy() }
            tone.delete()
        }
    }

    /** Whether macOS already lets us record the system's audio, without asking the user; not in Apple's headers. */
    private fun mayRecordSystemAudio(): Boolean {
        val coreFoundation = NativeLibrary.getInstance("CoreFoundation")
        val service = coreFoundation.getFunction("CFStringCreateWithCString")
            .invokePointer(arrayOf<Any?>(null, "kTCCServiceAudioCapture", UTF8))
        try {
            return NativeLibrary.getInstance("/System/Library/PrivateFrameworks/TCC.framework/TCC")
                .getFunction("TCCAccessPreflight").invokeInt(arrayOf<Any?>(service, null)) == TCC_GRANTED
        } finally {
            coreFoundation.getFunction("CFRelease").invokeVoid(arrayOf(service))
        }
    }

    /** A 440 Hz tone at full level, as a 16-bit mono WAV file. */
    private fun toneWav(seconds: Int): ByteArray {
        val data = SAMPLE_RATE * seconds * 2
        val out = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
        out.putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
        out.put("data".toByteArray()).putInt(data)
        repeat(SAMPLE_RATE * seconds) { out.putShort((sin(2 * PI * 440 * it / SAMPLE_RATE) * 30_000).toInt().toShort()) }
        return out.array()
    }

    private companion object {
        const val UTF8 = 0x08000100
        const val TCC_GRANTED = 0
    }
}
