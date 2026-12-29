package org.yapyap.media

import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.AudioTrackSink
import io.ktor.client.webrtc.media.getNative
import org.junit.Assume.assumeTrue
import org.yapyap.config.DesktopOs
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The microphone of a real Windows computer in a call. Opt-in: run with `-PintegrationTests=true` (see the test task
 * filter in `core/build.gradle.kts`), with a microphone and a speaker connected.
 */
class WindowsMicrophoneIntegrationTest {

    /** Nothing plays then, and Windows' own echo canceller, which libwebrtc records through, starts only while something does. */
    @Test
    fun openMic_otherSideSendsNoSound_microphoneRecords() {
        assumeTrue(DesktopOs.current == DesktopOs.WINDOWS)
        assumeTrue(MediaDevices.getAudioCaptureDevices().isNotEmpty() && MediaDevices.getAudioRenderDevices().isNotEmpty())
        mediaCallTest {
            val (alice, bob) = peer(alicePeer, withSound = true) to peer(bobPeer)
            connect(alice, bob)
            val mic = alice.native.openMic(AudioOptions()) {}
            val recorded = AtomicInteger()
            val sink = AudioTrackSink { _, _, _, _, _ -> recorded.incrementAndGet() }
            val track = mic.getNative()
            track.addSink(sink)
            stopBeforePeersClose { track.removeSink(sink) }

            alice.backend.attachTrack(bob.id, alice.media.addLocal(mic))

            awaitUntil("the microphone records", timeout = 10.seconds) { recorded.get() > 50 }

            alice.native.setPlayoutDevice(null, active = false)
            val before = recorded.get()
            awaitUntil("it goes on after the speaker was chosen", timeout = 10.seconds) { recorded.get() > before + 50 }
        }
    }
}
