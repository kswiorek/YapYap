package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId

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
 * What a media source is in a call. Sent as its track's own id, which the receiver reads from the remote
 * description's `a=msid` (the received track may carry another id), so it tells a camera from a screen without
 * any extra signal (docs/av/design.md §7.3, §13.1).
 */
internal enum class MediaRole(val trackId: String) {
    MIC("mic"),
    CAMERA("camera"),
    SCREEN("screen"),

    /** A screen share's sound: sent and watched with its [SCREEN]. */
    SCREEN_AUDIO("screen-audio");

    companion object {
        /** The role a received track's id names; null for an id no role uses. */
        fun ofTrackId(trackId: String): MediaRole? = entries.firstOrNull { it.trackId == trackId }
    }
}

internal enum class WatchedSource(val bit: Int) {
    CAMERA(0x01),
    SCREEN(0x02);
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

/** A device's own join to or leave from the room's call (the wire value and the call log's line vocabulary). */
public enum class CallChange {
    JOINED,
    LEFT,
}
