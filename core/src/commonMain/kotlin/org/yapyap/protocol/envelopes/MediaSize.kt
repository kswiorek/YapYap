package org.yapyap.protocol.envelopes

/** A picture's or video frame's width and height in pixels as shown; a rotated video's are already swapped. */
public data class MediaSize(val width: Int, val height: Int) {
    init {
        require(width in 1..MAX_EDGE && height in 1..MAX_EDGE) { "media size ${width}x$height out of range" }
    }

    /** Width over height, the shape a box takes until the media itself is read. */
    public val aspect: Float get() = width.toFloat() / height

    /** What a video's size is named and limited by ("720p"), whichever way it is turned. */
    internal val shorterSide: Int get() = minOf(width, height)

    public companion object {
        internal const val MAX_EDGE: Int = 1_000_000
    }
}
