package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MIN_CALL_VIDEO_SIDE
import kotlin.jvm.JvmInline

/** A rate of bits a second, as an upload budget or a voice's limit. */
@JvmInline
public value class Bitrate(public val bitsPerSecond: Long) {
    init {
        require(bitsPerSecond > 0) { "A bitrate is positive: $bitsPerSecond" }
    }

    /** The bits a second as libwebrtc and the wire take them; more than fit are as many as fit. */
    internal fun toIntBps(): Int = bitsPerSecond.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * The most of a video somebody takes (docs/modules/av/design.md §9.4), e.g. on a metered connection: frames of at most
 * [maxSize], at most [maxFrameRate] of them a second, in at most [maxBitrate]. Null leaves that to the sender, who sends
 * the lower of this and what they would send anyway. A device in a call names its own in [SystemPayload.CallPresence].
 */
public data class VideoLimit(
    val maxSize: MediaSize? = null,
    val maxFrameRate: Int? = null,
    val maxBitrate: Bitrate? = null,
) {
    init {
        require(maxSize == null || maxSize.shorterSide >= MIN_CALL_VIDEO_SIDE) {
            "$maxSize has a side under $MIN_CALL_VIDEO_SIDE"
        }
        require(maxFrameRate == null || maxFrameRate in 1..MAX_FRAME_RATE) {
            "Frame rate is 1 to $MAX_FRAME_RATE: $maxFrameRate"
        }
    }

    internal fun writeTo(writer: ByteWriter) {
        writer.writeNullable(maxSize) {
            writer.writeInt(it.width)
            writer.writeInt(it.height)
        }
        writer.writeNullable(maxFrameRate, writer::writeInt)
        writer.writeNullable(maxBitrate) { writer.writeInt(it.toIntBps()) }
    }

    public companion object {
        /** No limit at all. */
        public val NONE: VideoLimit = VideoLimit()

        public const val MAX_FRAME_RATE: Int = 240

        /** Reads what [writeTo] wrote; a frame rate above ours is as good as no limit, so it is taken as the highest. */
        internal fun readFrom(reader: ByteReader): VideoLimit = VideoLimit(
            maxSize = reader.readNullable { MediaSize(reader.readInt(), reader.readInt()) },
            maxFrameRate = reader.readNullable(reader::readInt)?.coerceAtMost(MAX_FRAME_RATE),
            maxBitrate = reader.readNullable(reader::readInt)?.let { Bitrate(it.toLong()) },
        )
    }
}
