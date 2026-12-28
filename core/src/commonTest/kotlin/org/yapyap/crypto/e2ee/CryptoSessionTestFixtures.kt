package org.yapyap.crypto.e2ee

import org.yapyap.crypto.e2ee.session.CryptoLimits
import org.yapyap.crypto.e2ee.session.CryptoWireCodec
import org.yapyap.crypto.e2ee.session.RatchetBootstrap
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.identity.SignedPreKeyRotation
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.routing.router.TransportLimits
import org.yapyap.wiring.MessageLimits

internal data class TestPeerIdentity(
    val device: DeviceIdentity,
    val signingPrivateKey: SigningPrivateKey,
    val encryptionPrivateKey: EncryptionPrivateKey,
    val signedPreKey: LocalSignedPreKey,
)

/** The two ends of a fresh ratchet (the initiator's bootstrap first) and the handshake's ephemeral public key. */
internal data class RatchetBootstraps(
    val initiator: RatchetBootstrap,
    val responder: RatchetBootstrap,
    val ephemeralPublicKey: ByteArray,
)

internal suspend fun ratchetBootstraps(crypto: CryptoProvider): RatchetBootstraps {
    val alice = buildTestPeerIdentity(crypto, "alice")
    val bob = buildTestPeerIdentity(crypto, "bob")
    val x3dh = X3dhHandshake(crypto)
    val initiator = x3dh.initiatorCompute3Dh(
        localIdentityKey = alice.encryptionPrivateKey,
        remote = PeerPreKeyBundle(bob.device.encryptionKey, bob.signedPreKey.preKey),
        ephemeral = crypto.generateEncryptionKeyPair(),
    )
    val responder = x3dh.responderCompute3Dh(
        localIdentityKey = bob.encryptionPrivateKey,
        localSignedPreKey = bob.signedPreKey,
        remoteIdentityKey = alice.device.encryptionKey,
        wire = initiator.wire,
    )
    return RatchetBootstraps(initiator.ratchetBootstrap, responder.ratchetBootstrap, initiator.wire.ephemeralPublicKey)
}

/** [peer] with a freshly generated signed prekey (same device keys), as after an SPK rotation. */
internal suspend fun rotateTestPeerSignedPreKey(
    crypto: CryptoProvider,
    peer: TestPeerIdentity,
    label: String,
): TestPeerIdentity {
    val spk = crypto.generateEncryptionKeyPair()
    val signedPreKey = SignedPreKey(
        id = SignedPreKeyId("spk-$label"),
        deviceId = peer.device.deviceId,
        publicKey = spk.publicKey,
        signature = crypto.signDetached(peer.signingPrivateKey, spk.publicKey.bytes),
    )
    return peer.copy(
        device = peer.device.copy(signedPreKey = signedPreKey),
        signedPreKey = LocalSignedPreKey(signedPreKey, spk.privateKey),
    )
}

internal suspend fun buildTestPeerIdentity(
    crypto: CryptoProvider,
    label: String,
): TestPeerIdentity {
    val signing = crypto.generateSigningKeyPair()
    val encryption = crypto.generateEncryptionKeyPair()
    val spk = crypto.generateEncryptionKeyPair()
    val deviceId = crypto.peerIdFromPublicKey(signing.publicKey)
    val spkId = SignedPreKeyId("spk-$label")
    val spkSignature = crypto.signDetached(signing.privateKey, spk.publicKey.bytes)
    val signedPreKey =
        SignedPreKey(id = spkId, deviceId = deviceId, publicKey = spk.publicKey, signature = spkSignature)
    return TestPeerIdentity(
        signingPrivateKey = signing.privateKey,
        device = DeviceIdentity(
            deviceId = deviceId,
            signingKey = signing.publicKey,
            encryptionKey = encryption.publicKey,
            signedPreKey = signedPreKey,
        ),
        encryptionPrivateKey = encryption.privateKey,
        signedPreKey = LocalSignedPreKey(signedPreKey, spk.privateKey),
    )
}

/** Legacy-equivalent capacity limits for tests (matches the pre-config crypto constants). */
internal fun testCryptoLimits() = CryptoLimits(
    maxSessionWireFrameBytes = 4 * 1024 * 1024,
    maxInnerPlaintextBytes = 256 * 1024,
    maxRatchetBodyBytes = 256 * 1024,
)

internal fun testCryptoWireCodec() = CryptoWireCodec(testCryptoLimits())

internal fun testTransportLimits() = TransportLimits(
    torMaxPayloadBytes = 4 * 1024 * 1024,
    webRtcMaxPayloadBytes = 1024 * 1024,
)

internal fun testMessageLimits() = MessageLimits.from(testTransportLimits())

/** [SignedPreKeyRotation] that returns [due] and records what the caller reported. */
internal class RecordingSignedPreKeyRotation(
    var due: SignedPreKey? = null,
) : SignedPreKeyRotation {
    val published = mutableListOf<SignedPreKeyId>()
    var pruneCalls = 0
        private set

    override suspend fun dueForPublication(): SignedPreKey? = due

    override suspend fun markPublished(id: SignedPreKeyId) {
        published += id
    }

    override suspend fun pruneRetired() {
        pruneCalls++
    }
}
