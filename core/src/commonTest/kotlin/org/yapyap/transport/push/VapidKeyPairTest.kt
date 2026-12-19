package org.yapyap.transport.push

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A gateway's self-generated VAPID key pair: its keyring form and its ES256 signatures. */
class VapidKeyPairTest {

    private suspend fun verifies(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean =
        CryptographyProvider.Default.get(ECDSA).publicKeyDecoder(EC.Curve.P256)
            .decodeFromByteArray(EC.PublicKey.Format.RAW, publicKey)
            .signatureVerifier(SHA256, ECDSA.SignatureFormat.RAW)
            .tryVerifySignature(data, signature)

    @Test
    fun generate_freshPair_publicKeyIsAnUncompressedP256Point() = runTest {
        val publicKey = VapidKeyPair.generate().publicKey

        assertEquals(65, publicKey.size)
        assertEquals(0x04, publicKey[0].toInt())
    }

    @Test
    fun sign_es256_isRawAndVerifiesWithThePublicKey() = runTest {
        val pair = VapidKeyPair.generate()
        val data = "header.claims".encodeToByteArray()

        val signature = pair.sign(data)

        assertEquals(64, signature.size, "JWT ES256 is r || s")
        assertTrue(verifies(pair.publicKey, data, signature))
    }

    @Test
    fun decodePrivateKey_encodedPrivateKey_restoresThePair() = runTest {
        val pair = VapidKeyPair.generate()

        val restored = VapidKeyPair.decodePrivateKey(pair.encodePrivateKey())
        val data = "after a restart".encodeToByteArray()

        assertContentEquals(pair.publicKey, restored.publicKey)
        assertTrue(verifies(pair.publicKey, data, restored.sign(data)))
    }

    @Test
    fun decodePrivateKey_notAKey_refusedWithoutCause() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            VapidKeyPair.decodePrivateKey(byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x00))
        }

        assertEquals(null, error.cause)
    }

    @Test
    fun toString_pair_printsAPublicKeyPrefixOnly() = runTest {
        val pair = VapidKeyPair.generate()
        val fullHex = pair.publicKey.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        val printed = pair.toString()

        assertTrue(printed.startsWith("VapidKeyPair(publicKey=04"), printed)
        assertFalse(printed.contains(fullHex))
    }
}
