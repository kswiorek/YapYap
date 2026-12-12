package org.yapyap.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessBitsTest {
    private fun encoded(bits: AccessBits): ByteArray = ByteWriter(40).also { bits.encode(it) }.toByteArray()

    @Test
    fun decode_fullLengthWithUnknownBits_keepsThemAndReEncodesIdentically() {
        val payload = ByteArray(MAX_ACCESS_BIT_BYTES)
        payload[0] = 0b1111_0101.toByte()
        payload[MAX_ACCESS_BIT_BYTES - 1] = 0x80.toByte()
        val bytes = byteArrayOf(MAX_ACCESS_BIT_BYTES.toByte()) + payload

        val decoded = AccessBits.decode(ByteReader(bytes))

        assertEquals(setOf(AccessBit.READ, AccessBit.REACT), decoded.known)
        assertTrue(decoded.has(AccessBit.READ))
        assertFalse(decoded.has(AccessBit.WRITE))
        assertContentEquals(bytes, encoded(decoded))
    }

    @Test
    fun equals_shortAndZeroPaddedLongForm_areEqualAndEncodeShortest() {
        val short = AccessBits.decode(ByteReader(byteArrayOf(1, 3)))
        val padded = AccessBits.decode(ByteReader(byteArrayOf(4, 3, 0, 0, 0)))

        assertEquals(short, padded)
        assertEquals(short.hashCode(), padded.hashCode())
        assertContentEquals(byteArrayOf(1, 3), encoded(padded))
    }

    @Test
    fun of_emptySet_encodesAsZeroCount() {
        assertContentEquals(byteArrayOf(0), encoded(AccessBits.of(emptySet())))
        assertNotEquals(AccessBits.of(emptySet()), AccessBits.of(setOf(AccessBit.READ)))
    }

    @Test
    fun hex_roundTrip_keepsBits() {
        val bits = AccessBits.of(setOf(AccessBit.READ, AccessBit.PIN))

        assertEquals("09", bits.toHex())
        assertEquals(bits, AccessBits.fromHex("09"))
        assertEquals(bits, AccessBits.fromHex("0900"))
        assertEquals(bits, AccessBits.fromHex(bits.toHex()))
    }

    @Test
    fun fromHex_junk_isNull() {
        assertNull(AccessBits.fromHex("0"))
        assertNull(AccessBits.fromHex("zz"))
        assertNull(AccessBits.fromHex("00".repeat(MAX_ACCESS_BIT_BYTES + 1)))
    }

    @Test
    fun maskOf_andSetOf_roundTrip() {
        val bits = setOf(AccessBit.WRITE, AccessBit.PIN)

        assertEquals(10, AccessBit.maskOf(bits))
        assertEquals(bits, AccessBit.setOf(10))
    }
}
