package org.yapyap.crypto.e2ee.policy

import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.LoadedSession
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.protocol.PeerId
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

internal object SimultaneousInitPolicy {

    /**
     * Whether the session the peer started with generation [inboundGeneration] becomes the canonical one, rather than
     * [canonicalRecord] staying it. A new session's generation is above every one its device knows of for the pair, so:
     * - One above ours was started by a peer that knew ours and gave it up: theirs.
     * - One below or equal to ours crossed ours on the way. While ours is unreplied, the higher generation wins at
     *   both ends, and of equal ones the higher device id's.
     * - Once the peer has replied on ours it is using ours, and the handshake is only a late first message. It can't be
     *   older than [lateFrameWindow]: past that the peer (an older version, or one that lost its state) did start again.
     */
    fun inboundResponderSessionIsCanonical(
        canonicalRecord: CryptoSessionRecord?,
        inboundGeneration: Int,
        localDeviceId: PeerId,
        peerDeviceId: PeerId,
        now: Instant,
        lateFrameWindow: Duration,
    ): Boolean {
        if (canonicalRecord == null || canonicalRecord.meta.role != SessionRole.INITIATOR) return true
        val ours = canonicalRecord.meta.sessionGeneration
        return when {
            inboundGeneration > ours -> true
            !isSimultaneousInit(canonicalRecord) -> now - canonicalRecord.meta.createdAt >= lateFrameWindow
            inboundGeneration < ours -> false
            else -> peerDeviceId.id > localDeviceId.id
        }
    }

    /**
     * Bootstrap from [SessionWireFrame.outerHandshake] when it starts a session we have not opened
     * yet: its generation is above that of every session the peer has started with us
     * ([latestResponderGeneration]). Our own initiator sessions don't count, since one of the peer's
     * may have crossed them on the way.
     */
    fun shouldBootstrapFromInboundHandshake(frame: SessionWireFrame, latestResponderGeneration: Int?): Boolean {
        if (frame.outerHandshake == null) return false
        return latestResponderGeneration == null || frame.sessionGeneration > latestResponderGeneration
    }

    /**
     * Both sides started a session before either heard from the other: our canonical session is an
     * initiator the peer has not replied to.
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
