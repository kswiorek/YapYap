package org.yapyap.crypto.e2ee

import org.yapyap.crypto.e2ee.session.CryptoWireLimits
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.e2ee.session.RatchetInnerPlaintext
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class CryptoWireCodecTest {

    private val codec = testCryptoWireCodec()

    private fun offer(idLength: Int = 20, keyLength: Int = 44) = OpkOffer(
        id = OneTimePreKeyId("k".repeat(idLength)),
        publicKey = EncryptionPublicKey(ByteArray(keyLength) { (it + 1).toByte() }),
    )

    private fun withOffer(offer: OpkOffer, bytes: ByteArray = byteArrayOf(5, 6, 7)) =
        RatchetInnerPlaintext.WithOpkOffer(bytes, offer)

    @Test
    fun withOpkOffer_roundTrip_keepsBytesAndOffer() {
        val original = withOffer(offer())

        val decoded = codec.decodeRatchetInnerPlaintext(codec.encode(original))

        assertIs<RatchetInnerPlaintext.WithOpkOffer>(decoded)
        assertContentEquals(original.bytes, decoded.bytes)
        assertEquals(original.offer.id, decoded.offer.id)
        assertEquals(original.offer.publicKey, decoded.offer.publicKey)
    }

    @Test
    fun withOpkOffer_roundTrip_atTheCaps() {
        val original = withOffer(
            offer(idLength = CryptoWireLimits.MAX_OPK_ID_BYTES, keyLength = CryptoWireLimits.MAX_OPK_PUBLIC_KEY_BYTES),
        )

        val decoded = codec.decodeRatchetInnerPlaintext(codec.encode(original))

        assertIs<RatchetInnerPlaintext.WithOpkOffer>(decoded)
        assertEquals(original.offer.id, decoded.offer.id)
        assertEquals(original.offer.publicKey, decoded.offer.publicKey)
    }

    @Test
    fun withOpkOffer_encode_neverExceedsEncodedOverheadPlusPayload() {
        val payload = ByteArray(10)
        val worstCase = withOffer(
            offer(idLength = CryptoWireLimits.MAX_OPK_ID_BYTES, keyLength = CryptoWireLimits.MAX_OPK_PUBLIC_KEY_BYTES),
            payload,
        )

        assertEquals(RatchetInnerPlaintext.ENCODED_OVERHEAD + payload.size, codec.encode(worstCase).size)
    }

    @Test
    fun withOpkOffer_encode_rejectsOversizedId() {
        assertFailsWith<IllegalArgumentException> {
            codec.encode(withOffer(offer(idLength = CryptoWireLimits.MAX_OPK_ID_BYTES + 1)))
        }
    }

    @Test
    fun withOpkOffer_encode_rejectsOversizedPublicKey() {
        assertFailsWith<IllegalArgumentException> {
            codec.encode(withOffer(offer(keyLength = CryptoWireLimits.MAX_OPK_PUBLIC_KEY_BYTES + 1)))
        }
    }

    @Test
    fun withOpkOffer_encode_rejectsEmptyPublicKey() {
        assertFailsWith<IllegalArgumentException> {
            codec.encode(withOffer(offer(keyLength = 0)))
        }
    }

    @Test
    fun withOpkOffer_decode_rejectsOversizedId() {
        val encoded = codec.encode(withOffer(offer(idLength = 20)))
        val idLengthOffset = 1 + 4 + 3
        val forged = encoded.copyOf()
        writeInt(forged, idLengthOffset, CryptoWireLimits.MAX_OPK_ID_BYTES + 1)

        assertFailsWith<CryptoSessionException.OversizedFrame> {
            codec.decodeRatchetInnerPlaintext(forged)
        }
    }

    @Test
    fun withOpkOffer_decode_rejectsOversizedPublicKey() {
        val encoded = codec.encode(withOffer(offer(idLength = 20, keyLength = 44)))
        val keyLengthOffset = 1 + 4 + 3 + 4 + 20
        val forged = encoded.copyOf()
        writeInt(forged, keyLengthOffset, CryptoWireLimits.MAX_OPK_PUBLIC_KEY_BYTES + 1)

        assertFailsWith<CryptoSessionException.OversizedFrame> {
            codec.decodeRatchetInnerPlaintext(forged)
        }
    }

    @Test
    fun withOpkOffer_decode_rejectsTrailingBytes() {
        val encoded = codec.encode(withOffer(offer()))

        assertFailsWith<IllegalArgumentException> {
            codec.decodeRatchetInnerPlaintext(encoded + byteArrayOf(0))
        }
    }

    @Test
    fun withOpkOffer_decode_rejectsTruncatedOffer() {
        val encoded = codec.encode(withOffer(offer()))

        assertFailsWith<Exception> {
            codec.decodeRatchetInnerPlaintext(encoded.copyOf(encoded.size - 5))
        }
    }

    private fun rawOfferFrame(id: ByteArray, key: ByteArray): ByteArray =
        ByteWriter(64).apply {
            writeByte(1)
            writeByteArray(byteArrayOf(5, 6, 7), 1024)
            writeByteArray(id, CryptoWireLimits.MAX_OPK_ID_BYTES)
            writeByteArray(key, CryptoWireLimits.MAX_OPK_PUBLIC_KEY_BYTES)
        }.toByteArray()

    @Test
    fun withOpkOffer_decode_blankId_decodesAsPayloadKeepingTheMessage() {
        val decoded = codec.decodeRatchetInnerPlaintext(rawOfferFrame("   ".encodeToByteArray(), ByteArray(44) { 1 }))

        assertIs<RatchetInnerPlaintext.Payload>(decoded)
        assertContentEquals(byteArrayOf(5, 6, 7), decoded.bytes)
    }

    @Test
    fun withOpkOffer_decode_emptyId_decodesAsPayloadKeepingTheMessage() {
        val decoded = codec.decodeRatchetInnerPlaintext(rawOfferFrame(ByteArray(0), ByteArray(44) { 1 }))

        assertIs<RatchetInnerPlaintext.Payload>(decoded)
        assertContentEquals(byteArrayOf(5, 6, 7), decoded.bytes)
    }

    @Test
    fun withOpkOffer_decode_emptyKey_decodesAsPayloadKeepingTheMessage() {
        val decoded = codec.decodeRatchetInnerPlaintext(rawOfferFrame("opk".encodeToByteArray(), ByteArray(0)))

        assertIs<RatchetInnerPlaintext.Payload>(decoded)
        assertContentEquals(byteArrayOf(5, 6, 7), decoded.bytes)
    }

    @Test
    fun withOpkOffer_decode_wellFormedRawOffer_staysAnOffer() {
        val decoded = codec.decodeRatchetInnerPlaintext(rawOfferFrame("opk".encodeToByteArray(), ByteArray(44) { 1 }))

        assertIs<RatchetInnerPlaintext.WithOpkOffer>(decoded)
    }

    private fun writeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}
