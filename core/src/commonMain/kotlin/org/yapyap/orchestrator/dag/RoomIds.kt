package org.yapyap.orchestrator.dag

import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload.RoomEvent
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.time.Instant

/**
 * Self-certifying room ids: a room's id is the hash of its genesis node's canonical bytes
 * ([RoomEvent.derivationBytes]). The DAG is the only place genesis nodes are created and
 * checked, so the derivation lives beside it.
 */
internal object RoomIds {

    /** Verify path: the id [genesis] must carry. */
    suspend fun derive(crypto: CryptoProvider, genesis: RoomEvent): RoomId =
        RoomId(crypto.hashedUuid(genesis.genesisDerivationBytes()))

    /** Append path: self-certifying id before construction. */
    suspend fun derive(
        crypto: CryptoProvider,
        genesisMessageId: MessageId,
        senderAccountId: AccountId,
        authorDeviceId: PeerId,
        createdAt: Instant,
        eventBytes: ByteArray,
    ): RoomId = RoomId(
        crypto.hashedUuid(
            RoomEvent.derivationBytes(
                genesisMessageId = genesisMessageId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                createdAt = createdAt,
                eventBytes = eventBytes,
            ),
        ),
    )

    /**
     * The one `DIRECT` room of the pair [a], [b] (docs/modules/friends/friends.md §3.1): symmetric, known to every device of
     * both accounts before anything is synced. Refuses a pair of one account.
     */
    suspend fun directRoomId(crypto: CryptoProvider, a: AccountId, b: AccountId): RoomId =
        RoomId(crypto.hashedUuid(RoomEvent.directDerivationBytes(a, b)))

    /** The room of [account] with itself (docs/greenfield/self-room.md §2), known to all its devices beforehand. */
    suspend fun selfRoomId(crypto: CryptoProvider, account: AccountId): RoomId =
        RoomId(crypto.hashedUuid(RoomEvent.selfDerivationBytes(account)))

    /**
     * Sole genesis append path. Derives the self-certifying id
     * internally — the caller never supplies a roomId, so
     * derive-for-A-but-construct-with-B is unrepresentable.
     * Returns the *unsigned* payload; signing follows via
     * [RoomEvent.withSignature] like every other payload type.
     */
    suspend fun createGenesis(
        crypto: CryptoProvider,
        genesisMessageId: MessageId,
        senderAccountId: AccountId,
        authorDeviceId: PeerId,
        createdAt: Instant,
        event: RoomEventPayload,
    ): RoomEvent {
        val eventBytes = event.encode()
        val roomId = derive(
            crypto = crypto,
            genesisMessageId = genesisMessageId,
            senderAccountId = senderAccountId,
            authorDeviceId = authorDeviceId,
            createdAt = createdAt,
            eventBytes = eventBytes,
        )
        return RoomEvent(
            messageId = genesisMessageId,
            roomId = roomId,
            senderAccountId = senderAccountId,
            authorDeviceId = authorDeviceId,
            prevIds = emptyList(),
            createdAt = createdAt,
            eventBytes = eventBytes,
        )
    }
}
