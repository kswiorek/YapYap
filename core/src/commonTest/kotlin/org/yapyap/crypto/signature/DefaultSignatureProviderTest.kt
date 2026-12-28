package org.yapyap.crypto.signature

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.testfixtures.FakeIdentities
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [DefaultSignatureProvider] signs with the local signing key and verifies against the peer's record. */
class DefaultSignatureProviderTest {

    private val crypto = DefaultCryptoProvider()

    private fun signerKnowingItself(device: TestPeerIdentity): DefaultSignatureProvider {
        val identities = FakeIdentities(local = device, peers = listOf(device))
        return DefaultSignatureProvider(identities, identities, crypto)
    }

    @Test
    fun signDetached_thenVerifyDetached_withRegisteredPeer_succeeds() = runTest {
        val device = buildTestPeerIdentity(crypto, "signer")
        val peerId = device.device.deviceId
        val signatureProvider = signerKnowingItself(device)

        val message = "router-bound payload".encodeToByteArray()
        val sig = signatureProvider.sign(message)

        assertTrue(signatureProvider.verify(peerId, message, sig))
    }

    @Test
    fun verifyDetached_falseWhenMessageModified() = runTest {
        val device = buildTestPeerIdentity(crypto, "signer")
        val peerId = device.device.deviceId
        val signatureProvider = signerKnowingItself(device)

        val message = "original".encodeToByteArray()
        val sig = signatureProvider.sign(message)
        val tampered = message + byteArrayOf(0)

        assertFalse(signatureProvider.verify(peerId, tampered, sig))
    }

    @Test
    fun verifyDetached_falseWhenSignatureTampered() = runTest {
        val device = buildTestPeerIdentity(crypto, "signer")
        val peerId = device.device.deviceId
        val signatureProvider = signerKnowingItself(device)

        val message = "integrity".encodeToByteArray()
        val sig = signatureProvider.sign(message).copyOf()
        sig[0] = (sig[0].toInt() xor 0xff).toByte()

        assertFalse(signatureProvider.verify(peerId, message, sig))
    }

    @Test
    fun verifyDetached_throwsWhenPeerUnknown() = runTest {
        val device = buildTestPeerIdentity(crypto, "signer")
        val signatureProvider = signerKnowingItself(device)

        val otherPeerId = crypto.peerIdFromPublicKey(crypto.generateSigningKeyPair().publicKey)
        val message = "m".encodeToByteArray()
        val sig = signatureProvider.sign(message)

        assertFailsWith<CryptoException.MissingDeviceRecord> { signatureProvider.verify(otherPeerId, message, sig) }
    }
}
