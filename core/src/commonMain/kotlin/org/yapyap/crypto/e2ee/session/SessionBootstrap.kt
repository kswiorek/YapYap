package org.yapyap.crypto.e2ee.session

import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.keys.EncryptionKeyPair
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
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
    private val oneTimePreKeys: OneTimePreKeyStore,
    private val peerOneTimePreKeys: PeerOneTimePreKeyStore,
    private val clock: Clock,
) {

    /**
     * A new initiator session on the peer's current signed prekey: 4-DH with the one-time prekey
     * the peer reserved for us when we hold one (used once, then dropped), else 3-DH.
     */
    suspend fun bootstrapInitiator(peerDeviceId: PeerId, sessionGeneration: Int): LoadedSession {
        val remote = peerKeys.resolvePeerPreKeyBundle(peerDeviceId)
        val offer = peerOneTimePreKeys.take(peerDeviceId)
        val ephemeral = crypto.generateEncryptionKeyPair()
        val localIdentityKey = localKeys.localDeviceEncryptionKey()
        val result = if (offer == null) {
            x3dh.initiatorCompute3Dh(localIdentityKey = localIdentityKey, remote = remote, ephemeral = ephemeral)
        } else {
            x3dh.initiatorCompute4Dh(
                localIdentityKey = localIdentityKey,
                remote = remote,
                ephemeral = ephemeral,
                oneTimePreKeyPublicKey = offer.publicKey,
                oneTimePreKeyId = offer.id.value,
            )
        }
        val session = DoubleRatchetSession.createInitiator(crypto, result.ratchetBootstrap)
        zeroizeInitiatorEphemeralMaterial(ephemeral, result)
        val now = clock.now()
        val meta = CryptoSessionMeta(
            role = SessionRole.INITIATOR,
            x3dhMode = result.wire.mode,
            handshakeSpkId = remote.signedPreKey.id.value,
            handshakeOpkId = offer?.id?.value,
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
        return bootstrapResponder(peerDeviceId, wire)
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

    /**
     * A responder session from the peer's handshake. A 4-DH handshake must name a one-time prekey
     * still reserved for that peer; the caller saves the session with that key as consumed.
     */
    private suspend fun bootstrapResponder(peerDeviceId: PeerId, wire: X3dhWireInfo): LoadedSession {
        val localSpk = localKeys.findLocalSignedPreKey(SignedPreKeyId(wire.signedPreKeyId))
            ?: throw CryptoSessionException.UnknownSignedPreKey(wire.signedPreKeyId)
        val remoteIk = peerKeys.resolvePeerIdentity(peerDeviceId).encryptionKey
        val localIdentityKey = localKeys.localDeviceEncryptionKey()
        val result = when (wire.mode) {
            X3dhMode.THREE_DH -> x3dh.responderCompute3Dh(
                localIdentityKey = localIdentityKey,
                localSignedPreKey = localSpk,
                remoteIdentityKey = remoteIk,
                wire = wire,
            )

            X3dhMode.FOUR_DH -> {
                val opkId = wire.oneTimePreKeyId
                    ?: throw CryptoSessionException.HandshakeMismatch("FOUR_DH handshake without a one-time prekey id")
                val opk = oneTimePreKeys.findReserved(OneTimePreKeyId(opkId), peerDeviceId)
                    ?: throw CryptoSessionException.UnknownOneTimePreKey(opkId)
                x3dh.responderCompute4Dh(
                    localIdentityKey = localIdentityKey,
                    localSignedPreKey = localSpk,
                    oneTimePreKey = opk,
                    remoteIdentityKey = remoteIk,
                    wire = wire,
                )
            }
        }
        val session = DoubleRatchetSession.createResponder(crypto, result.ratchetBootstrap)
        val now = clock.now()
        val meta = CryptoSessionMeta(
            role = SessionRole.RESPONDER,
            x3dhMode = wire.mode,
            handshakeSpkId = localSpk.id.value,
            handshakeOpkId = if (wire.mode == X3dhMode.FOUR_DH) wire.oneTimePreKeyId else null,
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
