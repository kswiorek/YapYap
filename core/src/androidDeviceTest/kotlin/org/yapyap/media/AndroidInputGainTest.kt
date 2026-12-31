package org.yapyap.media

import android.Manifest
import android.content.Intent
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The input gain in libwebrtc's own processing on a phone. It needs a steady, quiet sound in the microphone, such as a tone
 * played into an emulator's; without one it is skipped.
 */
class AndroidInputGainTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun setInputGain_whileTheMicrophoneIsOpen_amplifiesWhatIsSentOnly() = runBlocking<Unit> {
        // The library's hook outlives a media stack: the next one in the same process must work with it too.
        repeat(2) { openAndAmplify() }
    }

    private suspend fun openAndAmplify() {
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val media = DefaultMedia(AndroidMediaNative(context, NoRouter, NoScreen, MediaConfig()), scope)
        val asItIs = AudioOptions(echoCancellation = false, noiseSuppression = false, autoGain = AutoGain.OFF)
        val mic = assertNotNull(media.micTest(asItIs, VoiceGate.PushToTalk))
        try {
            delay(3.seconds)
            val plain = mic.settled()
            assumeTrue("no steady quiet sound in the microphone: ${plain.sent}", plain.sent in 0.01f..0.2f)
            for (gain in listOf(3.0, 0.5, 5.0, 1.0)) {
                media.setInputGain(gain)
                val now = mic.settled()
                Log.i("AndroidInputGainTest", "gain $gain: sent ${now.sent}, before ${now.before}; as it is ${plain.sent}")
                val expected = (plain.sent * gain.toFloat()).coerceAtMost(LIMIT)
                assertEquals(expected, now.sent, expected * 0.15f, "sent at gain $gain")
                assertEquals(plain.before, now.before, plain.before * 0.15f, "before the gain at $gain")
                assertTrue(now.sent <= LIMIT + 0.01f)
            }
        } finally {
            mic.close()
            media.stop()
            scope.cancel()
        }
    }

    private class Levels(val sent: Float, val before: Float)

    /** The levels once a changed gain has reached them. */
    private suspend fun MicTest.settled(): Levels {
        delay(1.seconds)
        val read = List(10) {
            delay(100.milliseconds)
            Levels(level.value, inputLevel.value)
        }
        return Levels(read.map { it.sent }.average().toFloat(), read.map { it.before }.average().toFloat())
    }

    private object NoRouter : CallAudioRouter {
        override fun play(output: CallOutput?) = Unit
    }

    private object NoScreen : ScreenCaptureAccess {
        override suspend fun ask(): Intent? = null
        override fun ended() = Unit
    }

    private companion object {
        /** -1 dBFS. */
        const val LIMIT = 0.891f
    }
}
