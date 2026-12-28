package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.media.JvmAudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The mic test on real WebRTC with no sound card: the microphone is a synthetic 440 Hz tone pushed through a
 * custom audio source, so the level and the loopback call carry a real signal. Opt-in: run with
 * `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`).
 */
class MicTestIntegrationTest {

    @Test
    fun micTest_syntheticMic_levelRisesAndPlaybackBecomesAvailable() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val native = SineMicNative(JvmMediaNative(HeadlessAudioDeviceModule(), MediaConfig()))
            val media = DefaultMedia(native, scope)
            var test: MicTest? = null
            var mediaClosed = false
            try {
                val mic = assertNotNull(media.micTest(AudioOptions(), VoiceGate.PushToTalk))
                test = mic
                native.startPushing(scope)
                withTimeout(15.seconds) { mic.level.first { it > 0.01f } }
                withTimeout(15.seconds) { mic.playbackAvailable.first { it } }
                mic.setPlayback(true)
                delay(500.milliseconds)
                // Stopped before the test closes: closing the test disposes the source the pusher feeds.
                native.stopPushing()
                // Straight into stop: its queued release must finish before the native stack goes.
                mic.close()
                mediaClosed = true
                media.stop()
            } finally {
                withContext(NonCancellable) {
                    native.stopPushing()
                    test?.close()
                    if (!mediaClosed) media.stop()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun stop_openTest_releasesItWithoutError() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val native = SineMicNative(JvmMediaNative(HeadlessAudioDeviceModule(), MediaConfig()))
            val media = DefaultMedia(native, scope)
            var test: MicTest? = null
            var mediaClosed = false
            try {
                val mic = assertNotNull(media.micTest(AudioOptions(), VoiceGate.PushToTalk))
                test = mic
                mediaClosed = true
                media.stop()
                mic.close()
            } finally {
                withContext(NonCancellable) {
                    native.stopPushing()
                    test?.close()
                    if (!mediaClosed) media.stop()
                    scope.cancel()
                }
            }
        }
    }

    /**
     * The platform stack with its microphone swapped for a synthetic one; every other member is the real
     * [JvmMediaNative]'s. The [AudioOptions] do not reach the synthetic source: a custom source bypasses the audio
     * processing that real capture applies.
     */
    private class SineMicNative(private val jvm: JvmMediaNative) : MediaNative by jvm {
        @Volatile
        private var mic: SineMic? = null

        override suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack =
            SineMic(jvm.factory).also { mic = it }.track

        fun startPushing(scope: CoroutineScope) {
            assertNotNull(mic).startPushing(scope)
        }

        suspend fun stopPushing() {
            mic?.stopPushing()
        }
    }

    /**
     * A synthetic microphone: a custom audio source carrying a continuous 440 Hz tone. Pushing starts only once the
     * track is in the loopback call; the source is disposed with the track.
     */
    private class SineMic(factory: PeerConnectionFactory) {
        private val source = CustomAudioSource()
        val track = JvmAudioTrack(
            factory.createAudioTrack(TRACK_ID, source),
            onDispose = { source.dispose() },
        )
        private var pusher: Job? = null

        fun startPushing(scope: CoroutineScope) {
            pusher = scope.launch {
                val buffer = ByteArray(FRAMES_PER_BUFFER * 2)
                val amplitude = 0.3 * Short.MAX_VALUE
                var frame = 0L
                while (isActive) {
                    for (i in 0 until FRAMES_PER_BUFFER) {
                        val sample = (sin(2 * PI * TONE_HZ * frame / SAMPLE_RATE) * amplitude).toInt()
                        buffer[2 * i] = sample.toByte()
                        buffer[2 * i + 1] = (sample shr 8).toByte()
                        frame++
                    }
                    source.pushAudio(buffer, 16, SAMPLE_RATE, 1, FRAMES_PER_BUFFER)
                    delay(10.milliseconds)
                }
            }
        }

        suspend fun stopPushing() {
            pusher?.cancelAndJoin()
            pusher = null
        }

        private companion object {
            const val TRACK_ID = "mic"
            const val SAMPLE_RATE = 48_000
            const val FRAMES_PER_BUFFER = 480
            const val TONE_HZ = 440.0
        }
    }
}
