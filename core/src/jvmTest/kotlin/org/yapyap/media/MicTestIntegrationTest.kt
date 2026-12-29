package org.yapyap.media

import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.WebRtcPeerConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.transport.webrtc.stats.WebRtcStatsParser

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
                suspend fun awaitPackets(aSecond: LongRange) = awaitUntil("$aSecond packets a second") {
                    val before = packetsSent(mic)
                    delay(1.seconds)
                    packetsSent(mic) - before in aSecond
                }
                awaitPackets(40L..60L)
                // As in a call, a limited voice comes in longer packets, also from the middle of the test.
                media.setVoiceLimit(Bitrate(16_000))
                awaitPackets(12L..22L)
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

    /** What the loopback's sending connection, private to the test, has sent. */
    private suspend fun packetsSent(test: MicTest): Long {
        val sender = DefaultMicTest::class.java.getDeclaredField("sender").apply { isAccessible = true }
        return WebRtcStatsParser.parse((sender.get(test) as WebRtcPeerConnection).getStatistics()).outbound.sumOf { it.packetsSent }
    }

    /**
     * The platform stack with its microphone swapped for a synthetic one; every other member is the real
     * [JvmMediaNative]'s. The [AudioOptions] do not reach the synthetic source: a custom source bypasses the audio
     * processing that real capture applies.
     */
    private class SineMicNative(private val jvm: JvmMediaNative) : MediaNative by jvm {
        @Volatile
        private var mic: SyntheticMic? = null

        override suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack =
            SyntheticMic(jvm.factory, sourceGoesWithTrack = true).also { mic = it }.track

        fun startPushing(scope: CoroutineScope) {
            assertNotNull(mic).startPushing(scope)
        }

        suspend fun stopPushing() {
            mic?.stopPushing()
        }
    }
}
