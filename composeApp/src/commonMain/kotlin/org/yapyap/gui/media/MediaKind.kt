package org.yapyap.gui.media

/** How a file is shown: inline as an image, or as a file card. */
enum class MediaKind { Image, Other }

private val INLINE_IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp")

/** Images Skia decodes everywhere show inline; anything else (HEIC, SVG, unknown) is a card. */
fun mediaKind(mimeType: String?): MediaKind =
    if (mimeType?.lowercase() in INLINE_IMAGE_TYPES) MediaKind.Image else MediaKind.Other
