package org.yapyap.gui.screens.setup

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InviteCodecTest {

    private val sampleInvite = buildList {
        // An invite-like payload: ids as hex strings, duplicate device id, ascii onion and random keys.
        fun addString(value: String) {
            val bytes = value.encodeToByteArray()
            add((bytes.size ushr 8).toByte())
            add((bytes.size and 0xFF).toByte())
            addAll(bytes.toList())
        }
        add(2); add(1); add(1)
        val hexId = "5465d74bb5ea2b0e109c3b631e9d48ee465f969d1de61299740b53d7cd442663"
        addString(hexId)
        addString("phone2")
        add(1); add(0); add(0); add(0); add(0); add(32)
        addAll(Random(1).nextBytes(32).toList())
        addString(hexId)
        add(0); add(0); add(0); add(0); add(32)
        addAll(Random(2).nextBytes(32).toList())
        add(1); add(0); add(0); add(0); add(0); add(32)
        addAll(Random(3).nextBytes(32).toList())
        addString("yapyap:spk-65bb053abc")
        add(0); add(0); add(0); add(32)
        addAll(Random(4).nextBytes(32).toList())
        add(0); add(0); add(0); add(64)
        addAll(Random(5).nextBytes(64).toList())
        addString(hexId)
        add(1); add(0); add(1)
        addString("adit5bowzpdl ytriecv3rl5nctco3mbt6flht6jmwko362gyzjwjdw2xph5nouifvdqqd.onion".replace(" ", ""))
        add(0); add(0); add(0); add(80)
        add(1); add(0); add(0); add(0); add(32)
        addAll(Random(6).nextBytes(32).toList())
        add(1); add(0); add(0); add(0); add(64)
        addAll(Random(7).nextBytes(64).toList())
    }.map { it.toByte() }.toByteArray()

    @Test
    fun encodeDecode_roundTripsInviteBytes() {
        val encoded = InviteCodec.encode(sampleInvite)
        assertTrue(encoded.startsWith("Y1"))
        assertContentEquals(sampleInvite, InviteCodec.decode(encoded))
    }

    @Test
    fun encode_usesQrAlphanumericCharactersOnly() {
        val encoded = InviteCodec.encode(sampleInvite)
        assertTrue(encoded.all { it in 'A'..'Z' || it in '2'..'7' || it == '0' || it == '1' })
    }

    @Test
    fun encodedCompressedPayload_isSmallerThanTheBytes() {
        val encoded = InviteCodec.encode(sampleInvite)
        val compressedBytes = (encoded.length - 2) * 5 / 8
        assertTrue(compressedBytes < sampleInvite.size, "$compressedBytes vs ${sampleInvite.size}")
    }

    @Test
    fun decode_legacyBase64Code_stillWorks() {
        val legacy = Base64Encoder.encode(sampleInvite)
        assertTrue(legacy.startsWith("AgE"))
        assertContentEquals(sampleInvite, InviteCodec.decode(legacy))
    }

    @Test
    fun decode_malformedOrEmpty_isNull() {
        listOf("", "   ", "Y1", "Y1!!!!", "Y1AAAA", "not base64 !!").forEach { text ->
            assertNull(InviteCodec.decode(text), text)
        }
    }

    @Test
    fun decode_whitespaceWrappedCode_stillDecodes() {
        val encoded = InviteCodec.encode(sampleInvite)
        val wrapped = encoded.chunked(40).joinToString("\n")
        assertContentEquals(sampleInvite, InviteCodec.decode("  $wrapped  "))
    }

    @Test
    fun base32_knownVectors() {
        assertEquals("MY", InviteBase32.encode(byteArrayOf('f'.code.toByte())))
        assertEquals("MZXW6", InviteBase32.encode("foo".encodeToByteArray()))
        assertEquals("MZXW6YTBOI", InviteBase32.encode("foobar".encodeToByteArray()))
        assertEquals("foobar", InviteBase32.decode("MZXW6YTBOI")!!.decodeToString())
    }
}
