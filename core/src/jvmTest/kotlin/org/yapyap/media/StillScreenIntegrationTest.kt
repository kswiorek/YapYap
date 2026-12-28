package org.yapyap.media

import dev.onvoid.webrtc.media.video.VideoContentHint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Three real WebRTC peers in one process and a synthetic screen that stops changing: its viewers are sent nothing more,
 * or hardly anything, a new one still gets the picture, and it goes on once it changes. Opt-in: run with `-PintegrationTests=true` (see the
 * test task filter in `core/build.gradle.kts`).
 */
class StillScreenIntegrationTest {

    @Test
    fun screen_standsStill_pausesUntilItChangesOrSomebodyNewWatches() = mediaCallTest(120.seconds) {
        val (alice, bob, carol) = listOf(peer(alicePeer), peer(bobPeer), peer(carolPeer))
        val screen = camera(alice, SourceKind.SCREEN)
        val still = StillPicture(4.seconds, repeat = null, offerAgain = 1.seconds, TimeSource.Monotonic)
        val track = alice.native.heldBack(screen.nativeTrack, VideoContentHint.DETAIL, still, onDispose = {})
        connect(alice, bob)
        connect(alice, carol)
        val format = VideoFormat(MediaSize(FRAME_WIDTH, FRAME_HEIGHT), 30)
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

    @Test
    fun screen_standsStillWithARepeat_itsViewerNeverMissesFramesLongEnoughToAskForThePicture() = mediaCallTest {
        val (alice, bob) = listOf(peer(alicePeer), peer(bobPeer))
        val screen = camera(alice, SourceKind.SCREEN)
        val still = StillPicture(4.seconds, MediaConfig().stillPictureRepeat, offerAgain = 1.seconds, TimeSource.Monotonic)
        val track = alice.native.heldBack(screen.nativeTrack, VideoContentHint.MOTION, still, onDispose = {})
        connect(alice, bob)
        val format = VideoFormat(MediaSize(FRAME_WIDTH, FRAME_HEIGHT), 30)
        alice.backend.attachTrack(bob.id, alice.media.addVideo(track, format, VideoContent.MOTION, still))
        val toBob = assertIs<WebRtcRemoteStreamEvent.Added>(withTimeout(30.seconds) { bob.events.receive() })
        screen.startPushing(scope)
        val frames = Channel<TimeSource.Monotonic.ValueTimeMark>(Channel.UNLIMITED)
        bob.media.setStreamEnabled(toBob.stream, true)
        assertNotNull(bob.media.showVideo(toBob.stream) { frames.trySend(TimeSource.Monotonic.markNow()) })
        frames.receive()

        screen.still = true
        var last = frames.receive()
        suspend fun gap(): Duration = frames.receive().let { next -> (next - last).also { last = next } }
        withTimeout(20.seconds) { while (gap() < 1.seconds) Unit }

        // libwebrtc's receiver asks after 3 s.
        repeat(4) { assertTrue(gap() in 1.seconds..2_500.milliseconds) }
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
