package org.yapyap.gui.media

import org.yapyap.protocol.envelopes.MediaSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class VideoShapeTest {
    @Test
    fun containerShape_mp4Identity_isSixteenByNine() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080))))

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
        assertEquals(Turn.None, shape.turn)
        assertEquals(16f / 9f, shape.displayAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_mp4_keepsFramePixels() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080))))

        assertEquals(1920, shape.frameWidth)
        assertEquals(1080, shape.frameHeight)
        assertEquals(MediaSize(1920, 1080), shape.displaySize)
    }

    @Test
    fun containerShape_turnedMp4_displaySizeSwapsWidthAndHeight() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080, a = 0, b = UNIT, c = -UNIT, d = 0))))

        assertEquals(MediaSize(1080, 1920), shape.displaySize)
    }

    @Test
    fun containerShape_webmDisplaySize_isTheDisplaySizeInPixels() {
        val video = pixelSize(640, 360) + ebml(DISPLAY_WIDTH, uint16(800)) + ebml(DISPLAY_HEIGHT, uint16(600))

        val shape = shapeOf(webm(tracks = ebml(TRACKS, ebml(TRACK_ENTRY, ebml(VIDEO, video)))))

        assertEquals(MediaSize(800, 600), shape.displaySize)
    }

    @Test
    fun containerShape_audioTrackFirst_readsVideoTrack() {
        val audio = box("trak", box("tkhd", tkhd(0, 0)))
        val video = box("trak", box("tkhd", tkhd(640, 480)))

        val shape = shapeOf(mp4(moov = box("moov", audio + video)))

        assertEquals(4f / 3f, shape.frameAspect, ASPECT_TOLERANCE)
        assertEquals(Turn.None, shape.turn)
    }

    @Test
    fun containerShape_clockwiseMatrix_turnsOneQuarter() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080, a = 0, b = UNIT, c = -UNIT, d = 0))))

        assertEquals(Turn.Quarter, shape.turn)
        assertEquals(1080f / 1920f, shape.displayAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_counterClockwiseMatrix_turnsThreeQuarters() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080, a = 0, b = -UNIT, c = UNIT, d = 0))))

        assertEquals(Turn.ThreeQuarters, shape.turn)
        assertEquals(1080f / 1920f, shape.displayAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_upsideDownMatrix_turnsTwoQuarters() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080, a = -UNIT, b = 0, c = 0, d = -UNIT))))

        assertEquals(Turn.Half, shape.turn)
        assertEquals(16f / 9f, shape.displayAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_version1TrackHeader_readsSize() {
        val shape = shapeOf(mp4(moov = moov(tkhd(1280, 720, version = 1))))

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
        assertEquals(Turn.None, shape.turn)
    }

    @Test
    fun containerShape_largeMdatAfterMoov_readsMoov() {
        val largeMdat = be32(0x7FFFFFF0) + "mdat".encodeToByteArray() + ByteArray(16)

        val shape = shapeOf(mp4(moov = moov(tkhd(1920, 1080)), extra = largeMdat))

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_smallMdatBeforeMoov_findsMoov() {
        val smallMdat = box("mdat", ByteArray(8))
        val file = box("ftyp", FTYP_PAYLOAD) + smallMdat + moov(tkhd(1920, 1080))

        val shape = shapeOf(file)

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_garbageBytes_isNull() {
        assertNull(containerShapeOrNull(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)))
    }

    @Test
    fun containerShape_emptySource_isNull() {
        assertNull(containerShapeOrNull(ByteArray(0)))
    }

    @Test
    fun containerShape_truncatedTrackHeader_isNull() {
        val full = mp4(moov = moov(tkhd(1920, 1080)))
        val truncated = full.copyOf(full.size - 20)

        assertNull(containerShapeOrNull(truncated))
    }

    @Test
    fun containerShape_webmPixelSizeOnly_isSixteenByNine() {
        val shape = shapeOf(webm(tracks = ebml(TRACKS, ebml(TRACK_ENTRY, ebml(VIDEO, pixelSize(640, 360))))))

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
        assertEquals(Turn.None, shape.turn)
    }

    @Test
    fun containerShape_webmDisplaySize_winsOverPixelSize() {
        val video = pixelSize(640, 360) + ebml(DISPLAY_WIDTH, uint16(800)) + ebml(DISPLAY_HEIGHT, uint16(600))

        val shape = shapeOf(webm(tracks = ebml(TRACKS, ebml(TRACK_ENTRY, ebml(VIDEO, video)))))

        assertEquals(4f / 3f, shape.frameAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_webmAudioTrackFirst_readsVideoTrack() {
        val audio = ebml(TRACK_ENTRY, ebml(0xE1, ebml(0xB5, uint16(48000))))
        val video = ebml(TRACK_ENTRY, ebml(VIDEO, pixelSize(640, 360)))

        val shape = shapeOf(webm(tracks = ebml(TRACKS, audio + video)))

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_webmUnknownSegmentSize_stillReads() {
        val tracks = ebml(TRACKS, ebml(TRACK_ENTRY, ebml(VIDEO, pixelSize(640, 360))))
        val file = ebml(EBML_HEADER, ebml(0x4282, "webm".encodeToByteArray())) +
                idBytes(SEGMENT) + UNKNOWN_SIZE + tracks

        val shape = shapeOf(file)

        assertEquals(16f / 9f, shape.frameAspect, ASPECT_TOLERANCE)
    }

    @Test
    fun containerShape_webmClusterBeforeTracks_isNull() {
        val cluster = ebml(CLUSTER, ebml(0xE7, byteArrayOf(0)))
        val tracks = ebml(TRACKS, ebml(TRACK_ENTRY, ebml(VIDEO, pixelSize(640, 360))))

        assertNull(containerShapeOrNull(webm(tracks = cluster + tracks)))
    }

    private fun shapeOf(file: ByteArray) = assertNotNull(containerShapeOrNull(file))

    private fun containerShapeOrNull(file: ByteArray): VideoShape? = containerShape(MemoryBytes(file))

    /** An in-memory file: [read] returns fewer bytes only at the end, and nothing past it. */
    private class MemoryBytes(private val data: ByteArray) : ByteSource {
        override val size: Long = data.size.toLong()

        override fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || offset >= size) return ByteArray(0)
            val end = minOf(size, offset + length).toInt()
            return data.copyOfRange(offset.toInt(), end)
        }
    }

    private companion object {
        const val ASPECT_TOLERANCE = 0.001f
        const val UNIT = 0x00010000
        const val EBML_HEADER = 0x1A45DFA3L
        const val SEGMENT = 0x18538067L
        const val TRACKS = 0x1654AE6BL
        const val TRACK_ENTRY = 0xAEL
        const val VIDEO = 0xE0L
        const val CLUSTER = 0x1F43B675L
        const val PIXEL_WIDTH = 0xB0L
        const val PIXEL_HEIGHT = 0xBAL
        const val DISPLAY_WIDTH = 0x54B0L
        const val DISPLAY_HEIGHT = 0x54BAL
        val FTYP_PAYLOAD = "isom".encodeToByteArray() + be32(512) + "isom".encodeToByteArray()
        val UNKNOWN_SIZE = ByteArray(8) { if (it == 0) 0x01.toByte() else 0xFF.toByte() }

        fun mp4(moov: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray =
            box("ftyp", FTYP_PAYLOAD) + moov + extra

        fun moov(tkhd: ByteArray): ByteArray = box("moov", box("trak", box("tkhd", tkhd)))

        /** An ISO box: 32-bit size including the 8-byte header, four-character type, payload. */
        fun box(type: String, payload: ByteArray): ByteArray =
            be32(8 + payload.size) + type.encodeToByteArray() + payload

        /**
         * A `tkhd` payload. Version 0 has 40 bytes before the matrix, version 1 has 52; then the 3x3
         * matrix (a, b, u, c, d, v, x, y, w) and the width and height as 16.16 fixed point.
         */
        fun tkhd(
            width: Int,
            height: Int,
            a: Int = UNIT,
            b: Int = 0,
            c: Int = 0,
            d: Int = UNIT,
            version: Int = 0,
        ): ByteArray {
            val beforeMatrix = ByteArray(if (version == 1) 52 else 40)
            beforeMatrix[0] = version.toByte()
            val matrix =
                be32(a) + be32(b) + be32(0) + be32(c) + be32(d) + be32(0) + be32(0) + be32(0) + be32(0x40000000)
            return beforeMatrix + matrix + be32(width shl 16) + be32(height shl 16)
        }

        fun be32(value: Int): ByteArray = byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )

        fun uint16(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())

        /** A Matroska file: an EBML header, then a Segment holding [tracks]. */
        fun webm(tracks: ByteArray): ByteArray =
            ebml(EBML_HEADER, ebml(0x4282, "webm".encodeToByteArray())) + ebml(SEGMENT, tracks)

        fun pixelSize(width: Int, height: Int): ByteArray =
            ebml(PIXEL_WIDTH, uint16(width)) + ebml(PIXEL_HEIGHT, uint16(height))

        /** An EBML element: the id bytes as written (the marker bit kept), then the size as a vint. */
        fun ebml(id: Long, payload: ByteArray): ByteArray = idBytes(id) + sizeBytes(payload.size.toLong()) + payload

        fun idBytes(id: Long): ByteArray {
            val count = when {
                id > 0xFFFFFF -> 4
                id > 0xFFFF -> 3
                id > 0xFF -> 2
                else -> 1
            }
            return ByteArray(count) { (id ushr (8 * (count - 1 - it))).toByte() }
        }

        /** The one-byte form below 127, the eight-byte form (0x01 then seven bytes) above. */
        fun sizeBytes(size: Long): ByteArray =
            if (size < 127) {
                byteArrayOf((0x80 or size.toInt()).toByte())
            } else {
                byteArrayOf(0x01) + ByteArray(7) { (size ushr (8 * (6 - it))).toByte() }
            }
    }
}
