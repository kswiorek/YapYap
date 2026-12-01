package org.yapyap.crypto.e2ee.session

import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.keys.EncryptionKeyPair
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.SignedPreKeyId
import kotlin.time.Clock

internal data class LoadedSession(
    val session: DoubleRatchetSession,
    var meta: CryptoSessionMeta,
)

internal class SessionBootstrap(
    private val crypto: CryptoProvider,
    private val x3dh: X3dhHandshake,
    private val sessionStore: CryptoSessionStore,
    private val localKeys: LocalKeys,
    private val peerKeys: PeerKeys,
    private val clock: Clock,
) {

    suspend fun bootstrapInitiator(peerDeviceId: PeerId, sessionGeneration: Int): LoadedSession {
        val remote = peerKeys.resolvePeerPreKeyBundle(peerDeviceId)
        val ephemeral = crypto.generateEncryptionKeyPair()
        val result = x3dh.initiatorCompute3Dh(
            localIdentityKey = localKeys.localDeviceEncryptionKey(),
            remote = remote,
            ephemeral = ephemeral,
        )
        val session = DoubleRatchetSession.createInitiator(crypto, result.ratchetBootstrap)
        zeroizeInitiatorEphemeralMaterial(ephemeral, result)
        val now = clock.now()
        val meta = CryptoSessionMeta(
            role = SessionRole.INITIATOR,
            x3dhMode = X3dhMode.THREE_DH,
            handshakeSpkId = remote.signedPreKey.id.value,
            initiatorEphemeralPublicKey = result.ephemeralKeyPair.publicKey.bytes,
            sessionGeneration = sessionGeneration,
            createdAt = now,
            updatedAt = now,
        )
        persist(peerDeviceId, session, meta)
        return LoadedSession(session, meta)
    }

    suspend fun bootstrapFromFrame(peerDeviceId: PeerId, frame: SessionWireFrame): LoadedSession {
        val wire = frame.outerHandshake ?: throw CryptoSessionException.HandshakeRequired(peerDeviceId)
        if (frame.sessionGeneration != wire.sessionGeneration) {
            throw CryptoSessionException.HandshakeMismatch(
                "sessionGeneration mismatch: frame=${frame.sessionGeneration}, wire=${wire.sessionGeneration}",
            )
        }
        return when (wire.mode) {
            X3dhMode.THREE_DH -> bootstrapResponder(peerDeviceId, wire)
            X3dhMode.FOUR_DH -> throw CryptoSessionException.HandshakeMismatch(
                "FOUR_DH handshakes are not accepted yet",
            )
        }
    }

    fun buildOutboundWire(peerDeviceId: PeerId, meta: CryptoSessionMeta): X3dhWireInfo {
        val ephemeralPublic = meta.initiatorEphemeralPublicKey
            ?: throw CryptoSessionException.MissingInitiatorEphemeral(peerDeviceId)
        return X3dhWireInfo(
            ephemeralPublicKey = ephemeralPublic,
            signedPreKeyId = meta.handshakeSpkId,
            sessionGeneration = meta.sessionGeneration,
            mode = meta.x3dhMode,
            oneTimePreKeyId = meta.handshakeOpkId,
        )
    }

    private suspend fun bootstrapResponder(peerDeviceId: PeerId, wire: X3dhWireInfo): LoadedSession {
        val localSpk = localKeys.findLocalSignedPreKey(SignedPreKeyId(wire.signedPreKeyId))
            ?: throw CryptoSessionException.UnknownSignedPreKey(wire.signedPreKeyId)
        val remoteIk = peerKeys.resolvePeerIdentity(peerDeviceId).encryptionKey
        val result = x3dh.responderCompute3Dh(
            localIdentityKey = localKeys.localDeviceEncryptionKey(),
            localSignedPreKey = localSpk,
            remoteIdentityKey = remoteIk,
            wire = wire,
        )
        val session = DoubleRatchetSession.createResponder(crypto, result.ratchetBootstrap)
        val now = clock.now()
        val meta = CryptoSessionMeta(
            role = SessionRole.RESPONDER,
            x3dhMode = X3dhMode.THREE_DH,
            handshakeSpkId = localSpk.id.value,
            initiatorEphemeralPublicKey = wire.ephemeralPublicKey,
            sessionGeneration = wire.sessionGeneration,
            createdAt = now,
            updatedAt = now,
        )
        return LoadedSession(session, meta)
    }

    private suspend fun persist(peerDeviceId: PeerId, session: DoubleRatchetSession, meta: CryptoSessionMeta) {
        sessionStore.save(
            CryptoSessionRecord(
                peerDeviceId = peerDeviceId,
                ratchetState = session.snapshot(),
                meta = meta.copy(updatedAt = clock.now()),
                canonical = true,
            ),
        )
    }

    private fun zeroizeInitiatorEphemeralMaterial(
        ephemeral: EncryptionKeyPair,
        result: X3dhInitiatorResult,
    ) {
        ephemeral.privateKey.bytes.fill(0)
        result.ephemeralKeyPair.privateKey.bytes.fill(0)
    }
}
