package org.yapyap.crypto.e2ee.manager

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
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

    private val sessionRestartFlow =
        MutableSharedFlow<PeerId>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val sessionRestarts: Flow<PeerId> = sessionRestartFlow.asSharedFlow()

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
        val inner = try {
            openFrame(remoteDeviceId, frame)
        } catch (error: CryptoSessionException) {
            if (faultOf(error).sessionsDisagree) giveUpSession(remoteDeviceId, frame, error)
            throw error
        }
        if (inner is RatchetInnerPlaintext.WithOpkOffer) {
            acceptOpkOffer(remoteDeviceId, inner.offer)
        }
        return inner.bytes
    }

    private suspend fun openFrame(remoteDeviceId: PeerId, frame: SessionWireFrame): RatchetInnerPlaintext {
        val latestResponderGeneration = sessionStore.latestGeneration(remoteDeviceId, SessionRole.RESPONDER)
        return if (SimultaneousInitPolicy.shouldBootstrapFromInboundHandshake(frame, latestResponderGeneration)) {
            decryptFromInboundHandshake(remoteDeviceId, frame, sessionStore.loadActiveCanonical(remoteDeviceId))
        } else {
            decryptWithExistingSession(remoteDeviceId, frame)
        }
    }

    /**
     * The peer sent [frame] on a session we cannot open, and nothing on that session would ever repair it: gives up
     * ours, so that our next message starts a new one, which the peer takes over
     * (docs/modules/e2ee.md "Recovering a broken session").
     *
     * A frame of an earlier session than our current one is most likely from before the peer learned of ours: only
     * once ours is older than any frame can be does it show that the peer never did.
     */
    private suspend fun giveUpSession(remoteDeviceId: PeerId, frame: SessionWireFrame, error: CryptoSessionException) {
        val now = clock.now()
        val sessions = sessionStore.loadSessions(remoteDeviceId)
        val current = sessions.firstOrNull { it.canonical && it.meta.status == SessionStatus.ACTIVE }
        if (current != null) {
            val config = sessionConfig.value
            val minAge = if (frame.sessionGeneration < current.meta.sessionGeneration) {
                config.supersededSessionRetention
            } else {
                config.sessionRestartCooldown
            }
            if (now - current.meta.createdAt < minAge) return
        }
        for (record in sessions) {
            if (record.meta.status != SessionStatus.ACTIVE) continue
            sessionStore.markSuperseded(remoteDeviceId, record.meta.role, record.meta.sessionGeneration, now)
        }
        // The next session must rank above the one the peer is on. The frame is not authenticated, so it can raise the
        // number only a little: a garbled one must not use up the counter.
        val known = sessions.maxOfOrNull { it.meta.sessionGeneration } ?: 0
        if (frame.sessionGeneration > known) {
            sessionStore.raiseGenerationMark(remoteDeviceId, minOf(frame.sessionGeneration, known + MAX_GENERATION_RAISE))
        }
        AppLog.warn(
            component = LogComponent.CRYPTO,
            event = LogEvent.SESSION_FAILED,
            message = "Can't open the peer's session; starting a new one",
            fields = mapOf(
                "peer" to remoteDeviceId,
                "generation" to frame.sessionGeneration,
                "ourGeneration" to current?.meta?.sessionGeneration,
                "ourRole" to current?.meta?.role,
                "reason" to error.message,
            ),
        )
        sessionRestartFlow.tryEmit(remoteDeviceId)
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
     * unless it lost to our own initiator session ([SimultaneousInitPolicy.inboundResponderSessionIsCanonical]);
     * then it is only kept to open what the peer sent on it.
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
        val responderIsCanonical = SimultaneousInitPolicy.inboundResponderSessionIsCanonical(
            canonicalRecord = canonicalRecord,
            inboundGeneration = frame.sessionGeneration,
            localDeviceId = localIdentity.getLocalDeviceId(),
            peerDeviceId = remoteDeviceId,
            now = clock.now(),
            lateFrameWindow = sessionConfig.value.supersededSessionRetention,
        )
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

        val mismatches = mutableListOf<Pair<CryptoSessionRecord, CryptoSessionException>>()
        for (record in records.sortedBy { it.meta.status }) {
            val loaded = LoadedSession(
                session = DoubleRatchetSession.fromState(crypto, record.ratchetState),
                meta = record.meta,
            )
            val inner = try {
                decryptRatchet(loaded.session, frame.ratchet)
            } catch (error: CryptoSessionException) {
                if (!faultOf(error).maybeOtherSession) throw error
                mismatches += record to error
                continue
            }
            persist(remoteDeviceId, loaded.session, loaded.meta, canonical = record.canonical)
            return inner
        }
        if (records.isEmpty()) throw CryptoSessionException.NoSession(remoteDeviceId, frame.sessionGeneration)
        // A session that knows the frame's chain as an old one is the frame's own: only its key is gone.
        mismatches.firstOrNull { it.second is CryptoSessionException.SupersededDhChain }?.let { throw it.second }
        throw CryptoSessionException.SessionCannotOpen(
            peerDeviceId = remoteDeviceId,
            sessionGeneration = frame.sessionGeneration,
            messageNumber = frame.ratchet.messageNumber,
            reasons = mismatches.map { (record, error) -> "${record.meta.role} ${record.meta.status}: ${error.message}" },
            cause = mismatches.first().second,
        )
    }

    /**
     * Why a frame did not open.
     *
     * @property sessionsDisagree the peer's later frames would fail like this one, rather than only these bytes being old
     *   or malformed.
     * @property maybeOtherSession the frame may be of another session than the one it was tried on.
     */
    private enum class FrameFault(val sessionsDisagree: Boolean, val maybeOtherSession: Boolean) {
        NOT_OPENED(sessionsDisagree = true, maybeOtherSession = true),
        NO_COMMON_SESSION(sessionsDisagree = true, maybeOtherSession = false),
        OLD(sessionsDisagree = false, maybeOtherSession = true),
        MALFORMED(sessionsDisagree = false, maybeOtherSession = false),
    }

    private fun faultOf(error: CryptoSessionException): FrameFault = when (error) {
        is CryptoSessionException.MessageSkipExceeded,
        is CryptoSessionException.DecryptionFailed,
            -> FrameFault.NOT_OPENED

        is CryptoSessionException.NoSession,
        is CryptoSessionException.SessionCannotOpen,
        is CryptoSessionException.UnknownSignedPreKey,
        is CryptoSessionException.UnknownOneTimePreKey,
        is CryptoSessionException.HandshakeRequired,
        is CryptoSessionException.HandshakeMismatch,
        is CryptoSessionException.MissingInitiatorEphemeral,
            -> FrameFault.NO_COMMON_SESSION

        is CryptoSessionException.Replay,
        is CryptoSessionException.SupersededDhChain,
            -> FrameFault.OLD

        is CryptoSessionException.OversizedFrame -> FrameFault.MALFORMED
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

    private companion object {
        /** The most a frame we cannot open raises our next session's generation by. */
        const val MAX_GENERATION_RAISE = 1_000
    }
}
