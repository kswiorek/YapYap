package org.yapyap.media

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * The voice detector in a real call. Opt-in: run with `-PintegrationTests=true` (see the test task filter in
 * `core/build.gradle.kts`), while the system's default microphone hears somebody speak. On Linux it can be a virtual
 * one: `pactl load-module module-null-sink sink_name=spoken media.class=Audio/Source/Virtual`, with a recording of
 * speech played to it by `pw-play --target spoken`.
 */
class VoiceActivityIntegrationTest {

    /**
     * The voice gate mutes the microphone until the detector hears a voice, so a detector that is deaf meanwhile keeps
     * it muted for good.
     */
    @Test
    fun voiceActivity_onlyMicrophoneMutedInACall_stillHears() = mediaCallTest {
        val config = MediaConfig()
        val (alice, bob) = peer(alicePeer, withSound = true) to peer(bobPeer)
        connect(alice, bob)
        val mic = alice.native.openMic(AudioOptions()) {}
        alice.backend.attachTrack(bob.id, alice.media.addLocal(mic))
        assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        suspend fun awaitHearing(whenever: String) {
            val heard = withTimeoutOrNull(10.seconds) {
                alice.native.voiceActivity(config.voiceActivityThreshold, config.voiceActivityHangover).first { it }
            }
            assertNotNull(heard, "the detector is deaf $whenever")
        }
        awaitHearing("while the microphone is on")

        mic.enable(false)

        awaitHearing("once the microphone is muted")
    }
}
