package org.yapyap.media

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Whether the frames of a shared screen go to its viewers (docs/modules/av/design.md §9.6): while the picture changes, and for
 * [wait] after it did, in which the encoder gets it sharp and lost packets are sent again. From then on the capture
 * holds its frames back but for one every [repeat], so that its viewers do not ask for the whole picture again; null: all
 * of them. A capture that hands over only what changes, as a phone's does, offers its last frame again every
 * [offerAgain]. [sendAgain] is for any thread, [passes] for the capture's.
 */
internal class StillPicture(
    private val wait: Duration,
    private val repeat: Duration?,
    val offerAgain: Duration,
    private val timeSource: TimeSource,
) {
    @Volatile
    private var needed: TimeMark = timeSource.markNow()
    private var sent: TimeMark = timeSource.markNow()

    /** Whether the frame the capture has now goes out, though it may show nothing new; one that does counts as sent. */
    fun passes(): Boolean {
        val due = repeat != null && sent.elapsedNow() >= repeat
        return (due || needed.elapsedNow() < wait).also { if (it) sent = timeSource.markNow() }
    }

    /** The picture changed, or somebody who has none yet is sent it. */
    fun sendAgain() {
        needed = timeSource.markNow()
    }
}

/**
 * What a video showed last, for a renderer that starts while it stands still, when no frame may come ([StillPicture]). It is
 * copied at most once [every], well within the time a picture that stopped changing is still sent, so the copy is
 * that picture.
 */
@OptIn(InternalCoroutinesApi::class)
internal class KeptPicture(private val every: Duration, private val timeSource: TimeSource) {
    private val lock = SynchronizedObject()
    private var copied: TimeMark? = null
    private var pixels = ByteArray(0)
    private var width = 0
    private var height = 0

    fun offer(frame: VideoFrame): Unit = synchronized(lock) {
        if (copied?.let { it.elapsedNow() < every } == true) return
        width = frame.width
        height = frame.height
        if (pixels.size != width * height * 4) pixels = ByteArray(width * height * 4)
        frame.writeBgra(pixels)
        copied = timeSource.markNow()
    }

    /**
     * Hands the picture to [frames], if there is one yet. As every [VideoFrame] it is valid only during that call, which
     * holds the lock: the next [offer] writes over it.
     */
    fun show(frames: (VideoFrame) -> Unit): Unit = synchronized(lock) {
        if (copied != null) frames(Copy())
    }

    private inner class Copy : VideoFrame {
        override val width: Int get() = this@KeptPicture.width
        override val height: Int get() = this@KeptPicture.height

        override fun writeBgra(into: ByteArray) {
            pixels.copyInto(into)
        }
    }
}
