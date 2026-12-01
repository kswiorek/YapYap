package org.yapyap.gui.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaKindTest {
    @Test
    fun mediaKind_inlineImageTypes_areImage() {
        listOf("image/png", "image/jpeg", "image/webp", "image/bmp").forEach {
            assertEquals(MediaKind.Image, mediaKind(it), it)
        }
    }

    @Test
    fun mediaKind_gif_isAnimated() {
        assertEquals(MediaKind.Animated, mediaKind("image/gif"))
    }

    @Test
    fun mediaKind_videoTypes_areVideo() {
        listOf("video/mp4", "video/webm", "video/quicktime", "video/x-matroska").forEach {
            assertEquals(MediaKind.Video, mediaKind(it), it)
        }
    }

    @Test
    fun mediaKind_mixedCase_isMatchedCaseInsensitively() {
        assertEquals(MediaKind.Image, mediaKind("IMAGE/PNG"))
        assertEquals(MediaKind.Image, mediaKind("Image/Jpeg"))
        assertEquals(MediaKind.Animated, mediaKind("IMAGE/GIF"))
        assertEquals(MediaKind.Video, mediaKind("Video/MP4"))
    }

    @Test
    fun mediaKind_null_isOther() {
        assertEquals(MediaKind.Other, mediaKind(null))
    }

    @Test
    fun mediaKind_unknownType_isOther() {
        assertEquals(MediaKind.Other, mediaKind("application/pdf"))
        assertEquals(MediaKind.Other, mediaKind(""))
    }

    @Test
    fun mediaKind_svgAndHeic_areOther() {
        assertEquals(MediaKind.Other, mediaKind("image/svg+xml"))
        assertEquals(MediaKind.Other, mediaKind("image/heic"))
    }

    @Test
    fun isImage_imageAndAnimated_areTrue() {
        assertTrue(MediaKind.Image.isImage)
        assertTrue(MediaKind.Animated.isImage)
    }

    @Test
    fun isImage_videoAndOther_areFalse() {
        assertFalse(MediaKind.Video.isImage)
        assertFalse(MediaKind.Other.isImage)
    }
}
