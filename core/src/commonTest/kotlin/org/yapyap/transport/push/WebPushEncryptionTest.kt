package org.yapyap.transport.push

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** RFC 8291 `aes128gcm` encryption, checked against the RFC's Appendix A and by decrypting it back. */
class WebPushEncryptionTest {

    private val provider = CryptographyProvider.Default
    private val encryption = WebPushEncryption()

    private fun b64(value: String): ByteArray = PushJwt.base64Url.decode(value)

    // RFC 8291 Appendix A.
    private val plaintext = b64("V2hlbiBJIGdyb3cgdXAsIEkgd2FudCB0byBiZSBhIHdhdGVybWVsb24")
    private val senderPublic =
        b64("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")
    private val senderPrivate = b64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")
    private val receiverPublic =
        b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
    private val receiverPrivate = b64("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94")
    private val salt = b64("DGv6ra1nlYgDCS1FRnbzlw")
    private val authSecret = b64("BTBZMqHH6r4Tts7J_aSIgg")
    private val rfcHeader = b64(
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK" +
                "6PBru3jl7A8",
    )
    private val rfcCiphertext =
        b64("8pfeW0KbunFT06SuDKoJH9Ql87S1QUrdirN6GcG7sFz1y1sqLgVi1VhjVkHsUoEsbI_0LpXMuGvnzQ")

    private suspend fun ecdhPrivateKey(raw: ByteArray): ECDH.PrivateKey =
        provider.get(ECDH).privateKeyDecoder(EC.Curve.P256).decodeFromByteArray(EC.PrivateKey.Format.RAW, raw)

    @Test
    fun encrypt_rfc8291AppendixA_producesTheRfcBody() = runTest {
        val body = encryption.encrypt(
            plaintext = plaintext,
            receiverPublicKey = receiverPublic,
            authSecret = authSecret,
            senderPrivateKey = ecdhPrivateKey(senderPrivate),
            senderPublicKey = senderPublic,
            salt = salt,
        )

        assertContentEquals(rfcHeader + rfcCiphertext, body)
    }

    @Test
    fun decryptFixture_rfc8291AppendixA_givesTheRfcPlaintext() = runTest {
        val receiverKey = ecdhPrivateKey(receiverPrivate)

        val opened = decryptAes128Gcm(rfcHeader + rfcCiphertext, receiverKey, receiverPublic, authSecret)

        assertEquals("When I grow up, I want to be a watermelon", opened.decodeToString())
    }

    @Test
    fun encrypt_freshKeys_decryptsBackWithNewSaltAndKeyEachTime() = runTest {
        val receiver = WebPushReceiver.generate()

        val first = encryption.encrypt(plaintext, receiver.publicKey, receiver.authSecret)
        val second = encryption.encrypt(plaintext, receiver.publicKey, receiver.authSecret)

        assertContentEquals(plaintext, receiver.decrypt(first))
        assertContentEquals(plaintext, receiver.decrypt(second))
        assertFalse(first.copyOfRange(0, 16).contentEquals(second.copyOfRange(0, 16)), "salt reused")
        assertFalse(first.copyOfRange(21, 86).contentEquals(second.copyOfRange(21, 86)), "sender key reused")
    }

    @Test
    fun encrypt_header_statesRecordSizeAndSenderKey() = runTest {
        val receiver = WebPushReceiver.generate()

        val body = encryption.encrypt(plaintext, receiver.publicKey, receiver.authSecret)

        assertContentEquals(byteArrayOf(0, 0, 0x10, 0), body.copyOfRange(16, 20), "rs is 4096")
        assertEquals(65, body[20].toInt(), "idlen is a P-256 point")
        assertEquals(0x04, body[21].toInt(), "keyid is an uncompressed point")
        assertEquals(WebPushEncryption.HEADER_BYTES + plaintext.size + 1 + WebPushEncryption.TAG_BYTES, body.size)
    }

    @Test
    fun encrypt_largestPlaintext_fillsTheRecordExactly() = runTest {
        val receiver = WebPushReceiver.generate()
        val largest = Random.nextBytes(WebPushEncryption.MAX_PLAINTEXT_BYTES)

        val body = encryption.encrypt(largest, receiver.publicKey, receiver.authSecret)

        assertEquals(WebPushEncryption.RECORD_SIZE, body.size)
        assertContentEquals(largest, receiver.decrypt(body))
    }

    @Test
    fun encrypt_plaintextOverBound_refused() = runTest {
        val receiver = WebPushReceiver.generate()

        val tooLarge = ByteArray(WebPushEncryption.MAX_PLAINTEXT_BYTES + 1)

        assertFailsWith<IllegalArgumentException> {
            encryption.encrypt(tooLarge, receiver.publicKey, receiver.authSecret)
        }
    }

    @Test
    fun encrypt_receiverKeyNotAPoint_refused() = runTest {
        assertFailsWith<IllegalArgumentException> {
            encryption.encrypt(plaintext, ByteArray(65), authSecret)
        }
    }

    @Test
    fun newReceiverKeys_areFreshEachTime_andTakeAnEncryptedBody() = runTest {
        val first = encryption.newReceiverKeys()
        val second = encryption.newReceiverKeys()

        assertFalse(first.publicKey.contentEquals(second.publicKey))
        assertFalse(first.authSecret.contentEquals(second.authSecret))
        encryption.encrypt(plaintext, first.publicKey, first.authSecret)
    }
}
