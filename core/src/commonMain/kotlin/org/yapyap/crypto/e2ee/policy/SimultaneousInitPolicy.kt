package org.yapyap.crypto.e2ee.policy

import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.LoadedSession
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.protocol.PeerId
import kotlin.time.Clock

internal object SimultaneousInitPolicy {

    /**
     * Simultaneous-init tie-break: the peer with the lower device id is the canonical responder;
     * the higher id keeps the canonical initiator session when both sides sent first.
     */
    fun inboundResponderSessionIsCanonical(localDeviceId: PeerId, peerDeviceId: PeerId): Boolean =
        peerDeviceId.id > localDeviceId.id

    /**
     * Bootstrap from [SessionWireFrame.outerHandshake] when it starts a session we have not opened
     * yet. A handshake's generation counts the *peer's* initiator sessions, so it is compared only
     * with our latest RESPONDER generation for that peer ([latestResponderGeneration]); never with
     * our own initiator counter, which runs independently.
     */
    fun shouldBootstrapFromInboundHandshake(frame: SessionWireFrame, latestResponderGeneration: Int?): Boolean {
        if (frame.outerHandshake == null) return false
        return latestResponderGeneration == null || frame.sessionGeneration > latestResponderGeneration
    }

    /**
     * Both sides started a session before either heard from the other: our canonical session is an
     * initiator the peer has not replied to. Only then does the device-id tie-break decide; an
     * established initiator session is one the peer has abandoned by starting its own.
     */
    fun isSimultaneousInit(canonicalRecord: CryptoSessionRecord?): Boolean =
        canonicalRecord != null &&
                canonicalRecord.meta.role == SessionRole.INITIATOR &&
                canonicalRecord.ratchetState.recvMessageNumber == 0

    /** The initiator re-attaches the handshake until the peer has replied on the session. */
    fun shouldAttachOutboundWire(loaded: LoadedSession): Boolean =
        loaded.meta.role == SessionRole.INITIATOR && loaded.session.snapshot().recvMessageNumber == 0

    /**
     * The peer started generation [frame]'s session: its older initiator sessions — our RESPONDER
     * rows of lower generation — are abandoned. Superseded rows still decrypt late frames until pruned.
     */
    suspend fun supersedeAbandonedResponderSessions(
        sessionStore: CryptoSessionStore,
        clock: Clock,
        remoteDeviceId: PeerId,
        frame: SessionWireFrame,
    ) {
        for (record in sessionStore.loadSessions(remoteDeviceId)) {
            if (record.meta.role == SessionRole.RESPONDER &&
                record.meta.status == SessionStatus.ACTIVE &&
                record.meta.sessionGeneration < frame.sessionGeneration
            ) {
                sessionStore.markSuperseded(remoteDeviceId, SessionRole.RESPONDER, record.meta.sessionGeneration, clock.now())
            }
        }
    }
}
