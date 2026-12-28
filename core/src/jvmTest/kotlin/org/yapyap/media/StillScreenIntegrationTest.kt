package org.yapyap.media

import dev.onvoid.webrtc.media.video.VideoContentHint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Three real WebRTC peers in one process and a synthetic screen that stops changing: its viewers are sent nothing more,
 * a new one still gets the picture, and it goes on once it changes. Opt-in: run with `-PintegrationTests=true` (see the
 * test task filter in `core/build.gradle.kts`).
 */
class StillScreenIntegrationTest {

    @Test
    fun screen_standsStill_pausesUntilItChangesOrSomebodyNewWatches() = mediaCallTest(120.seconds) {
        val (alice, bob, carol) = listOf(peer(alicePeer), peer(bobPeer), peer(carolPeer))
        val screen = camera(alice, SourceKind.SCREEN)
        val still = StillPicture(4.seconds, TimeSource.Monotonic)
        val track = alice.native.heldBack(screen.nativeTrack, VideoContentHint.DETAIL, still, onDispose = {})
        connect(alice, bob)
        connect(alice, carol)
        val format = VideoFormat(VideoSize(FRAME_WIDTH, FRAME_HEIGHT), 30)
        val source = alice.media.addVideo(track, format, VideoContent.DETAIL, still)
        alice.backend.attachTrack(bob.id, source)
        val toBob = assertIs<WebRtcRemoteStreamEvent.Added>(withTimeout(30.seconds) { bob.events.receive() })
        screen.startPushing(scope)
        suspend fun packetsInASecond(to: MediaPeer): Long {
            suspend fun sent() = checkNotNull(alice.backend.stats(to.id)).outbound
                .filter { it.kind == WebRtcMediaKind.VIDEO }.sumOf { it.packetsSent }
            val before = sent()
            delay(1.seconds)
            return sent() - before
        }
        awaitUntil("the moving screen reaches bob") { packetsInASecond(bob) > 20 }

        screen.still = true
        awaitUntil("nothing more goes to bob") { packetsInASecond(bob) == 0L }

        // Bob opens another view of it, and carol starts to watch.
        withTimeout(5.seconds) { firstFrame(bob, toBob) }
        alice.backend.attachTrack(carol.id, source)
        val toCarol = assertIs<WebRtcRemoteStreamEvent.Added>(withTimeout(30.seconds) { carol.events.receive() })
        withTimeout(30.seconds) { firstFrame(carol, toCarol) }
        awaitUntil("nothing more goes to anyone") { packetsInASecond(bob) + packetsInASecond(carol) == 0L }

        screen.still = false
        awaitUntil("the screen moves again for both") { packetsInASecond(bob) > 20 && packetsInASecond(carol) > 20 }
    }

    /** Waits for the first frame a new renderer of [added] gets at [peer], and ends the renderer. */
    private suspend fun firstFrame(peer: MediaPeer, added: WebRtcRemoteStreamEvent.Added) {
        peer.media.setStreamEnabled(added.stream, true)
        val shown = CompletableDeferred<Unit>()
        val subscription = assertNotNull(peer.media.showVideo(added.stream) { shown.complete(Unit) })
        shown.await()
        subscription.close()
    }
}
