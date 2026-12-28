package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoWireLimits
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import kotlin.test.Test
import kotlin.test.assertFailsWith

class CryptoWireLimitsTest {

    @Test
    fun sessionWireFrame_decode_rejectsOversizedBlob() {
        assertFailsWith<CryptoSessionException.OversizedFrame> {
            testCryptoWireCodec().decodeSessionWireFrame(
                ByteArray(testCryptoLimits().maxSessionWireFrameBytes + 1),
            )
        }
    }

    @Test
    fun ratchetCiphertext_decode_rejectsOversizedDhPublicKeyLength() {
        val bytes = ByteArray(8)
        bytes[0] = 0
        bytes[1] = 0
        bytes[2] = 0
        bytes[3] = (CryptoWireLimits.MAX_DH_PUBLIC_KEY_BYTES + 1).toByte()

        assertFailsWith<IllegalArgumentException> {
            testCryptoWireCodec().decodeRatchetCiphertext(bytes)
        }
    }

    @Test
    fun ratchetCiphertext_decode_rejectsOversizedBodyLength() = runTest {
        val crypto = DefaultCryptoProvider()
        val alice = DoubleRatchetSession.createInitiator(crypto, ratchetBootstraps(crypto).initiator)
        val frame = alice.encrypt("hello".encodeToByteArray())
        val codec = testCryptoWireCodec()

        val maxBody = testCryptoLimits().maxRatchetBodyBytes
        val tamperedSize = ByteArray(4)
        tamperedSize[0] = ((maxBody + 1) ushr 24).toByte()
        tamperedSize[1] = ((maxBody + 1) ushr 16).toByte()
        tamperedSize[2] = ((maxBody + 1) ushr 8).toByte()
        tamperedSize[3] = (maxBody + 1).toByte()

        val encoded = codec.encode(frame)
        val bodySizeOffset = 4 + frame.dhPublicKey.size + 4 + 4
        val forged = encoded.copyOf()
        tamperedSize.copyInto(forged, bodySizeOffset)

        assertFailsWith<CryptoSessionException.OversizedFrame> {
            codec.decodeRatchetCiphertext(forged)
        }
    }
}
