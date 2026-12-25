package org.yapyap.crypto.e2ee.manager

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.e2ee.policy.SimultaneousInitPolicy
import org.yapyap.crypto.e2ee.session.CryptoLimits
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.CryptoWireCodec
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.LoadedSession
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.e2ee.session.RatchetCiphertext
import org.yapyap.crypto.e2ee.session.RatchetInnerPlaintext
import org.yapyap.crypto.e2ee.session.SessionBootstrap
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.e2ee.session.X3dhWireInfo
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.time.Clock

internal class DefaultCryptoSessionManager(
    private val crypto: CryptoProvider,
    private val x3dh: X3dhHandshake,
    private val sessionStore: CryptoSessionStore,
    private val localIdentity: LocalIdentity,
    private val localKeys: LocalKeys,
    private val peerKeys: PeerKeys,
    private val oneTimePreKeys: OneTimePreKeyStore,
    private val peerOneTimePreKeys: PeerOneTimePreKeyStore,
    private val cryptoLimits: CryptoLimits,
    private val clock: Clock = Clock.System,
    private val sessionConfig: StateFlow<CryptoSessionConfig>,
    private val peerLocks: CryptoPeerLocks,
) : CryptoSessionManager {

    private val codec = CryptoWireCodec(cryptoLimits)

    private val sessionBootstrap = SessionBootstrap(
        crypto = crypto,
        x3dh = x3dh,
        sessionStore = sessionStore,
        localKeys = localKeys,
        peerKeys = peerKeys,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        clock = clock,
    )

    override suspend fun encryptMessage(
        remoteDeviceId: PeerId,
        bytes: ByteArray,
    ): ByteArray = peerLocks.withPeerLock(remoteDeviceId) {
        codec.encode(encryptMessageUnderLock(remoteDeviceId, bytes))
    }

    override suspend fun decryptMessage(
        remoteDeviceId: PeerId,
        frameBytes: ByteArray,
    ): ByteArray {
        val frame = codec.decodeSessionWireFrame(frameBytes)
        return peerLocks.withPeerLock(remoteDeviceId) {
            decryptMessageUnderLock(remoteDeviceId, frame)
        }
    }

    private suspend fun encryptMessageUnderLock(
        remoteDeviceId: PeerId,
        bytes: ByteArray,
    ): SessionWireFrame {
        require(bytes.size <= cryptoLimits.maxInnerPlaintextBytes) {
            "inner plaintext size ${bytes.size} exceeds max ${cryptoLimits.maxInnerPlaintextBytes}"
        }
        var loaded = loadCanonicalSession(remoteDeviceId)
        if (loaded != null && SimultaneousInitPolicy.shouldAttachOutboundWire(loaded) &&
            handshakeSignedPreKeyIsStale(remoteDeviceId, loaded.meta)
        ) {
            // The peer rotated before replying: our handshake names a prekey it is retiring.
            // Start the next generation on its current prekey (docs/modules/e2ee.md "SPK rotation").
            sessionStore.markSuperseded(remoteDeviceId, loaded.meta.role, loaded.meta.sessionGeneration, clock.now())
            loaded = null
        }
        var outerHandshake: X3dhWireInfo? = null

        if (loaded == null) {
            val generation = sessionStore.nextInitiatorGeneration(remoteDeviceId)
            loaded = sessionBootstrap.bootstrapInitiator(remoteDeviceId, generation)
            outerHandshake = sessionBootstrap.buildOutboundWire(remoteDeviceId, loaded.meta)
        } else if (SimultaneousInitPolicy.shouldAttachOutboundWire(loaded)) {
            outerHandshake = sessionBootstrap.buildOutboundWire(remoteDeviceId, loaded.meta)
        }

        // Every message offers the key we reserved for this peer's next bootstrap to us.
        val inner = RatchetInnerPlaintext.WithOpkOffer(bytes, oneTimePreKeys.offerFor(remoteDeviceId))
        val ratchet = loaded.session.encrypt(codec.encode(inner))
        persist(remoteDeviceId, loaded.session, loaded.meta)

        return SessionWireFrame(
            sessionGeneration = loaded.meta.sessionGeneration,
            outerHandshake = outerHandshake,
            ratchet = ratchet,
        )
    }

    private suspend fun decryptMessageUnderLock(
        remoteDeviceId: PeerId,
        frame: SessionWireFrame,
    ): ByteArray {
        val latestResponderGeneration = sessionStore.latestGeneration(remoteDeviceId, SessionRole.RESPONDER)
        val inner = if (SimultaneousInitPolicy.shouldBootstrapFromInboundHandshake(frame, latestResponderGeneration)) {
            decryptFromInboundHandshake(remoteDeviceId, frame, sessionStore.loadActiveCanonical(remoteDeviceId))
        } else {
            decryptWithExistingSession(remoteDeviceId, frame)
        }
        if (inner is RatchetInnerPlaintext.WithOpkOffer) {
            acceptOpkOffer(remoteDeviceId, inner.offer)
        }
        return inner.bytes
    }

    /**
     * Keeps the peer's offer for our next bootstrap to it (docs/modules/e2ee.md "One-time prekeys").
     * - The same offer again (every message carries it) costs one lookup and changes nothing.
     * - An offer one of our stored initiator sessions already used is ignored: copies of a consumed
     *   offer still in flight, or an older one delivered late, must not be stored again. Any such
     *   copy is younger than the content lifetime, and superseded sessions outlive that
     *   (`supersededSessionRetention`), so the session that used it is still stored.
     * - When our current session is an unreplied 4-DH one built on a different key, the peer no
     *   longer holds that key (a reservation changes only when used), so the session can never be
     *   opened: start the next generation.
     */
    private suspend fun acceptOpkOffer(remoteDeviceId: PeerId, offer: OpkOffer) {
        if (peerOneTimePreKeys.latestOfferId(remoteDeviceId) == offer.id) return
        if (crypto.oneTimePreKeyIdFromPublicKey(offer.publicKey) != offer.id) return
        val sessions = sessionStore.loadSessions(remoteDeviceId)
        if (sessions.any { it.meta.role == SessionRole.INITIATOR && it.meta.handshakeOpkId == offer.id.value }) return
        val canonical = sessions.firstOrNull { it.canonical && it.meta.status == SessionStatus.ACTIVE }
        if (canonical != null &&
            canonical.meta.role == SessionRole.INITIATOR &&
            canonical.meta.x3dhMode == X3dhMode.FOUR_DH &&
            canonical.ratchetState.recvMessageNumber == 0
        ) {
            sessionStore.markSuperseded(remoteDeviceId, canonical.meta.role, canonical.meta.sessionGeneration, clock.now())
        }
        peerOneTimePreKeys.store(remoteDeviceId, offer)
    }

    /**
     * Opens the peer's new session from its handshake. The new responder session becomes canonical
     * unless this is a simultaneous start (our own initiator session is still unreplied) that the
     * device-id tie-break gives to our initiator. An established initiator session of ours is one
     * the peer abandoned by starting its own, so it is superseded.
     */
    private suspend fun decryptFromInboundHandshake(
        remoteDeviceId: PeerId,
        frame: SessionWireFrame,
        canonicalRecord: CryptoSessionRecord?,
    ): RatchetInnerPlaintext {
        val bootstrapped = sessionBootstrap.bootstrapFromFrame(remoteDeviceId, frame)
        val inner = decryptRatchet(bootstrapped.session, frame.ratchet)

        SimultaneousInitPolicy.supersedeAbandonedResponderSessions(sessionStore, clock, remoteDeviceId, frame)

        val simultaneous = SimultaneousInitPolicy.isSimultaneousInit(canonicalRecord)
        val responderIsCanonical = !simultaneous ||
                SimultaneousInitPolicy.inboundResponderSessionIsCanonical(localIdentity.getLocalDeviceId(), remoteDeviceId)
        val ourInitiator = canonicalRecord?.takeIf { it.meta.role == SessionRole.INITIATOR }
        if (ourInitiator != null && responderIsCanonical) {
            sessionStore.setCanonical(remoteDeviceId, SessionRole.INITIATOR, ourInitiator.meta.sessionGeneration, canonical = false)
            if (!simultaneous || sessionConfig.value.supersedeRogueSessionsAfterSimultaneousInit) {
                sessionStore.markSuperseded(remoteDeviceId, SessionRole.INITIATOR, ourInitiator.meta.sessionGeneration, clock.now())
            }
        }
        persist(
            remoteDeviceId,
            bootstrapped.session,
            bootstrapped.meta,
            canonical = responderIsCanonical,
            consumedOneTimePreKey = bootstrapped.meta.handshakeOpkId?.let { OneTimePreKeyId(it) },
        )
        if (bootstrapped.meta.handshakeOpkId != null) {
            oneTimePreKeys.finishConsumed()
        }
        if (!responderIsCanonical && sessionConfig.value.supersedeRogueSessionsAfterSimultaneousInit) {
            sessionStore.markSuperseded(remoteDeviceId, SessionRole.RESPONDER, frame.sessionGeneration, clock.now())
        }
        return inner
    }

    private suspend fun decryptWithExistingSession(
        remoteDeviceId: PeerId,
        frame: SessionWireFrame,
    ): RatchetInnerPlaintext {
        val records = sessionStore.loadSessions(remoteDeviceId)
            .filter { it.meta.sessionGeneration == frame.sessionGeneration }
        records.find { it.ratchetState.remoteDhPublicKey.contentEquals(frame.ratchet.dhPublicKey) }
            ?.let { return decryptAndPersist(remoteDeviceId, frame, it) }

        for (record in records.sortedBy { it.meta.status }) {
            val loaded = LoadedSession(
                session = DoubleRatchetSession.fromState(crypto, record.ratchetState),
                meta = record.meta,
            )
            val inner = tryDecryptRatchet(loaded.session, frame.ratchet) ?: continue
            persist(remoteDeviceId, loaded.session, loaded.meta, canonical = record.canonical)
            return inner
        }
        if (records.isEmpty()) throw CryptoSessionException.NoSession(remoteDeviceId)
        throw CryptoSessionException.SessionCannotOpen(
            remoteDeviceId,
            frame.sessionGeneration,
            frame.ratchet.messageNumber,
        )
    }

    private suspend fun tryDecryptRatchet(
        session: DoubleRatchetSession,
        ratchet: RatchetCiphertext,
    ): RatchetInnerPlaintext? {
        val plaintext = try {
            session.decrypt(ratchet)
        } catch (error: Throwable) {
            if (!isCandidateMismatch(error)) {
                throw error
            }
            return null
        }
        return codec.decodeRatchetInnerPlaintext(plaintext)
    }

    private fun isCandidateMismatch(error: Throwable): Boolean =
        when (error) {
            is CryptoSessionException.Replay,
            is CryptoSessionException.SupersededDhChain,
            is CryptoSessionException.MessageSkipExceeded,
            is CryptoSessionException.DecryptionFailed,
                -> true

            else -> false
        }

    private suspend fun decryptAndPersist(
        remoteDeviceId: PeerId,
        frame: SessionWireFrame,
        record: CryptoSessionRecord,
    ): RatchetInnerPlaintext {
        val session = DoubleRatchetSession.fromState(crypto, record.ratchetState)
        val inner = decryptRatchet(session, frame.ratchet)
        persist(remoteDeviceId, session, record.meta, canonical = record.canonical)
        return inner
    }

    private suspend fun decryptRatchet(
        session: DoubleRatchetSession,
        ratchet: RatchetCiphertext,
    ): RatchetInnerPlaintext {
        val plaintext = session.decrypt(ratchet)
        return codec.decodeRatchetInnerPlaintext(plaintext)
    }

    private suspend fun handshakeSignedPreKeyIsStale(peerDeviceId: PeerId, meta: CryptoSessionMeta): Boolean {
        val current = peerKeys.currentSignedPreKeyId(peerDeviceId) ?: return false
        return current.value != meta.handshakeSpkId
    }

    private suspend fun loadCanonicalSession(peerDeviceId: PeerId): LoadedSession? {
        val record = sessionStore.loadActiveCanonical(peerDeviceId) ?: return null
        return LoadedSession(
            session = DoubleRatchetSession.fromState(crypto, record.ratchetState),
            meta = record.meta,
        )
    }

    private suspend fun persist(
        peerDeviceId: PeerId,
        session: DoubleRatchetSession,
        meta: CryptoSessionMeta,
        canonical: Boolean = true,
        consumedOneTimePreKey: OneTimePreKeyId? = null,
    ) {
        val now = clock.now()
        sessionStore.save(
            CryptoSessionRecord(
                peerDeviceId = peerDeviceId,
                ratchetState = session.snapshot(),
                meta = meta.copy(updatedAt = now),
                canonical = canonical,
            ),
            consumedOneTimePreKey,
        )
    }
}
