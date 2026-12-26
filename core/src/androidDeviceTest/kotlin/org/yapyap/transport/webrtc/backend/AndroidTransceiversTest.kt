package org.yapyap.transport.webrtc.backend

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.webrtc.AndroidWebRtcEngine
import io.ktor.client.webrtc.media.AndroidAudioTrack
import kotlinx.coroutines.runBlocking
import org.webrtc.MediaConstraints
import org.yapyap.media.AndroidMediaNative
import org.yapyap.media.CallAudioRouter
import org.yapyap.media.CallOutput
import org.yapyap.media.MediaConfig
import org.yapyap.media.ScreenCaptureAccess
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Android's PeerConnection disposes the transceivers and senders it handed out before each time it lists them again,
 * the one returned when a track was added included; reading a receiver's mid must leave the held sender usable, or the
 * next microphone change on that connection throws.
 */
class AndroidTransceiversTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun receiverMid_afterTrackAdded_leavesTheSenderUsable() = runBlocking {
        val media = AndroidMediaNative(context, NoopCallAudioRouter, NoopScreenCapture, MediaConfig())
        val factory = checkNotNull((media.engine as AndroidWebRtcEngine).config.rtcFactory)
        val source = factory.createAudioSource(MediaConstraints())
        val track = AndroidAudioTrack(factory.createAudioTrack("mic", source), onDispose = { source.dispose() })
        val connection = media.engine.createPeerConnection {}
        try {
            val sender = assertNotNull(addTrackOnOwnTransceiver(connection, track))

            assertNull(receiverMid(connection, "no-such-track"))

            sender.replaceTrack(null)
            sender.replaceTrack(track)
        } finally {
            connection.close()
            track.close()
            media.close()
        }
    }
}

private object NoopCallAudioRouter : CallAudioRouter {
    override fun play(output: CallOutput?) = Unit
}

private object NoopScreenCapture : ScreenCaptureAccess {
    override suspend fun ask(): Intent? = null
    override fun ended() = Unit
}
