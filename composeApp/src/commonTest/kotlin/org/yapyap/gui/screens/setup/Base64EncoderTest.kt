package org.yapyap.gui.screens.setup

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Base64EncoderTest {

    @Test
    fun decode_encodedBytes_roundTrips() {
        val bytes = ByteArray(64) { it.toByte() }

        assertContentEquals(bytes, Base64Encoder.decode(Base64Encoder.encode(bytes)))
    }

    @Test
    fun decode_encodedEmptyPayload_isNull() {
        assertNull(Base64Encoder.decode(Base64Encoder.encode(byteArrayOf())))
    }

    @Test
    fun decode_lineWrappedText_ignoresWhitespace() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val wrapped = Base64Encoder.encode(bytes).chunked(4).joinToString("\n")

        assertContentEquals(bytes, Base64Encoder.decode("  $wrapped  \n"))
    }

    @Test
    fun decode_malformedText_isNull() {
        listOf("", "   ", "!!!", "ABC", "AB=C", "A===", "TWFu!").forEach { text ->
            assertNull(Base64Encoder.decode(text), text)
        }
    }

    @Test
    fun encode_knownVector_matchesBase64() {
        assertEquals("TWFu", Base64Encoder.encode("Man".encodeToByteArray()))
        assertEquals("Man", Base64Encoder.decode("TWFu")!!.decodeToString())
    }
}
