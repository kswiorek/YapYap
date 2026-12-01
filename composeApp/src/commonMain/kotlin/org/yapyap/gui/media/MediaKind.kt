package org.yapyap.gui.media

/** How a file is shown in a message. */
enum class MediaKind {
    /** A still image, drawn inline through Coil. */
    Image,

    /** A GIF: plays inline on its own, looping, with no controls. */
    Animated,

    /** A video: an inline player that starts on click, with a full view. */
    Video,

    /** Anything else: a file card. */
    Other,
}

/** Still images and GIFs: what the files page's thumbnails and its Images filter cover. */
val MediaKind.isImage: Boolean get() = this == MediaKind.Image || this == MediaKind.Animated

private val INLINE_IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/bmp")
private val ANIMATED_TYPES = setOf("image/gif")

/** Containers every desktop backend of the player opens (MP4 and WebM) plus the common ones most do. */
private val VIDEO_TYPES = setOf("video/mp4", "video/webm", "video/quicktime", "video/x-matroska")

/** Images Skia decodes everywhere show inline; anything else (HEIC, SVG, unknown) is a card. */
fun mediaKind(mimeType: String?): MediaKind = when (mimeType?.lowercase()) {
    in INLINE_IMAGE_TYPES -> MediaKind.Image
    in ANIMATED_TYPES -> MediaKind.Animated
    in VIDEO_TYPES -> MediaKind.Video
    else -> MediaKind.Other
}
