package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MIN_CALL_VIDEO_SIDE

internal enum class CallPresenceState(val wireValue: Byte) {
    JOINED(1),
    LEFT(2);

    companion object {
        fun fromWireValue(value: Byte): CallPresenceState =
            entries.firstOrNull { it.wireValue == value }
                ?: error("Unsupported call presence state wire value: $value")
    }
}

internal data class CallFlags(
    val muted: Boolean = false,
    val deafened: Boolean = false,
    val camera: Boolean = false,
    val streaming: Boolean = false,
) {
    /** Whether the participant sends [source]. */
    fun sends(source: WatchedSource): Boolean = when (source) {
        WatchedSource.CAMERA -> camera
        WatchedSource.SCREEN -> streaming
    }

    fun toWire(): Byte {
        var value = 0
        if (muted) value = value or 0x01
        if (deafened) value = value or 0x02
        if (camera) value = value or 0x04
        if (streaming) value = value or 0x08
        return value.toByte()
    }

    companion object {
        fun fromWire(b: Byte): CallFlags {
            val value = b.toInt() and 0xFF
            return CallFlags(
                muted = (value and 0x01) != 0,
                deafened = (value and 0x02) != 0,
                camera = (value and 0x04) != 0,
                streaming = (value and 0x08) != 0,
            )
        }
    }
}

/**
 * A media source a participant can send, and what it is in a call. Sent as its track's own id
 * ([trackId]), which the receiver reads from the remote description's `a=msid` (the received track may carry
 * another id), so it tells a camera from a screen without any extra signal (docs/modules/av/design.md §7.3, §13.1).
 */
public enum class SourceKind(internal val trackId: String) {
    MIC("mic"),
    CAMERA("camera"),
    SCREEN("screen"),

    /** A screen share's sound: published after its [SCREEN] and gone with it, sent to whoever watches the screen. */
    SCREEN_AUDIO("screen-audio");

    /** The watchable source this goes with (a screen's sound with its screen); the microphone is none. */
    internal val watched: WatchedSource
        get() = when (this) {
            CAMERA -> WatchedSource.CAMERA
            SCREEN, SCREEN_AUDIO -> WatchedSource.SCREEN
            MIC -> throw IllegalArgumentException("The microphone opens with join; it is not published or watched")
        }

    public companion object {
        /** The kind a received track's id names; null for an id no kind uses. */
        internal fun ofTrackId(trackId: String): SourceKind? = entries.firstOrNull { it.trackId == trackId }

        /**
         * The source a received track was sent as, by its [trackId] (docs/modules/av/design.md §7.3); audio without a
         * known id is the microphone, the one audio source a device sends. Null for video no kind names.
         */
        internal fun ofTrack(trackId: String, audio: Boolean): SourceKind? =
            ofTrackId(trackId) ?: MIC.takeIf { audio }
    }
}

internal enum class WatchedSource(val bit: Int) {
    CAMERA(0x01),
    SCREEN(0x02);

    val kind: SourceKind
        get() = when (this) {
            CAMERA -> SourceKind.CAMERA
            SCREEN -> SourceKind.SCREEN
        }
}

internal data class CallWatch(
    val account: AccountId,
    val sources: Set<WatchedSource>,
) {
    init {
        require(sources.isNotEmpty()) { "CallWatch sources must not be empty" }
    }

    fun toWire(): Byte {
        var value = 0
        for (source in sources) value = value or source.bit
        return value.toByte()
    }

    companion object {
        fun fromWire(account: AccountId, b: Byte): CallWatch {
            val value = b.toInt() and 0xFF
            val sources = WatchedSource.entries.filter { (value and it.bit) != 0 }.toSet()
            require(sources.isNotEmpty()) { "CallWatch sources byte has no known bit set: $value" }
            return CallWatch(account, sources)
        }
    }
}

/**
 * The most of one video a device takes from the others (docs/modules/av/design.md §9): frames of at most [maxWidth] by
 * [maxHeight] pixels, [maxFrameRate] of them a second, in [maxBitrateBps]. Null leaves that to the sender, who sends the
 * lower of this and what it would send anyway.
 */
internal data class CallVideoLimit(
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    val maxFrameRate: Int? = null,
    val maxBitrateBps: Int? = null,
) {
    init {
        require((maxWidth == null) == (maxHeight == null)) { "A frame size is both sides or none" }
        require(maxWidth == null || maxWidth >= MIN_CALL_VIDEO_SIDE) { "maxWidth is under $MIN_CALL_VIDEO_SIDE" }
        require(maxHeight == null || maxHeight >= MIN_CALL_VIDEO_SIDE) { "maxHeight is under $MIN_CALL_VIDEO_SIDE" }
        require(maxFrameRate == null || maxFrameRate > 0) { "maxFrameRate must be > 0" }
        require(maxBitrateBps == null || maxBitrateBps > 0) { "maxBitrateBps must be > 0" }
    }

    fun writeTo(writer: ByteWriter) =
        listOf(maxWidth, maxHeight, maxFrameRate, maxBitrateBps).forEach { writer.writeNullable(it, writer::writeInt) }

    companion object {
        fun readFrom(reader: ByteReader): CallVideoLimit = CallVideoLimit(
            maxWidth = reader.readNullable(reader::readInt),
            maxHeight = reader.readNullable(reader::readInt),
            maxFrameRate = reader.readNullable(reader::readInt),
            maxBitrateBps = reader.readNullable(reader::readInt),
        )
    }
}

/** A device's own join to or leave from the room's call (the wire value and the call log's line vocabulary). */
public enum class CallChange {
    JOINED,
    LEFT,
}
