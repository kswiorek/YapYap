package org.yapyap.media

import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.AudioTrackSink
import io.ktor.client.webrtc.media.getNative
import kotlinx.coroutines.delay
import org.junit.Assume.assumeTrue
import org.yapyap.config.DesktopOs
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The microphone of a real Windows computer in a call. Opt-in: run with `-PintegrationTests=true` (see the test task
 * filter in `core/build.gradle.kts`), with a microphone and a speaker connected.
 */
class WindowsMicrophoneIntegrationTest {

    /** Nothing plays then, and Windows' own echo canceller, which libwebrtc prefers, would start only while something does. */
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

    /** Playout stops then, and with it, for good, a recording through Windows' own echo canceller. */
    @Test
    fun remoteVoiceEnds_microphoneOpen_goesOnRecording() {
        assumeTrue(DesktopOs.current == DesktopOs.WINDOWS)
        assumeTrue(MediaDevices.getAudioCaptureDevices().isNotEmpty() && MediaDevices.getAudioRenderDevices().isNotEmpty())
        mediaCallTest {
            val alice = peer(alicePeer, withSound = true)
            val (bob, carol) = peer(bobPeer) to peer(carolPeer)
            connect(alice, bob)
            connect(alice, carol)
            val mic = alice.native.openMic(AudioOptions()) {}
            alice.backend.attachTrack(bob.id, alice.media.addLocal(mic))
            carol.backend.attachTrack(alice.id, carol.media.addLocal(mic(carol).track))
            assertIs<WebRtcRemoteStreamEvent.Added>(alice.events.receive())
            val recorded = AtomicInteger()
            val sink = AudioTrackSink { _, _, _, _, _ -> recorded.incrementAndGet() }
            val track = mic.getNative()
            track.addSink(sink)
            stopBeforePeersClose { track.removeSink(sink) }
            awaitUntil("the microphone records", timeout = 10.seconds) { recorded.get() > 50 }

            carol.backend.closeSession(alice.id)
            assertIs<WebRtcRemoteStreamEvent.Ended>(alice.events.receive())

            // Windows' canceller ended it only seconds later.
            delay(8.seconds)
            val before = recorded.get()
            awaitUntil("it still records", timeout = 5.seconds) { recorded.get() > before + 50 }
        }
    }
}
