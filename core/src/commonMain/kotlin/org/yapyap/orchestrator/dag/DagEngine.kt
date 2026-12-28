package org.yapyap.orchestrator.dag

import kotlinx.coroutines.flow.Flow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload

/**
 * Sole writer of message rows (docs/modules/room events.md §3: the engine is the sole
 * verdict writer — and exposes no reads at all). All message lookups go through
 * the persistence repositories (`MessageRepository` for messages,
 * `CausalHoldRepository` for gaps, `RoomRepository` for membership); state
 * changes surface on [verificationStateChanges], new arrivals on the inbound
 * pipeline's `ingestResults`.
 */
internal interface DagEngine {
    /**
     * Chains a new message off the room's covering antichain and stores it.
     *
     * @throws DagException.FrontierUnavailable when the chainable frontier is empty.
     * @throws DagException.LocalDeviceUnconfirmed outside GLOBAL while the local device is provisional.
     */
    suspend fun append(roomId: RoomId, draft: MessageDraft): DagPayload

    /**
     * Sole genesis append path: mints the message id, derives the self-certifying
     * room id from it (never supplied — derive-for-A-but-construct-with-B is
     * unrepresentable), ensures the rooms row for the messages FK, signs, and
     * stores the node VERIFIED + ancestry-complete.
     *
     * Never a `DIRECT` room: those come only through [ensureDirectGenesis].
     *
     * @throws DagException.RoomAlreadyExists if the derived room already holds messages.
     * @throws DagException.LocalDeviceUnconfirmed while the local device is provisional.
     */
    suspend fun createRoom(draft: RoomCreatedDraft): DagPayload.RoomEvent

    /**
     * The `DIRECT` genesis path (docs/modules/friends/friends.md §3.3): when this device holds no `VERIFIED` genesis of the
     * local account's DM with [other], mints one (the pair as members, no name, settings or owner), stores it
     * VERIFIED + ancestry-complete and returns it; otherwise returns null. A DM may get several geneses, one per device
     * that wrote first, and the next node merges them. The caller folds and sends a minted genesis with its write.
     *
     * @throws IllegalArgumentException when [other] is the local account.
     * @throws DagException.LocalDeviceUnconfirmed while the local device is provisional.
     */
    suspend fun ensureDirectGenesis(other: AccountId): DagPayload.RoomEvent?

    /**
     * The same for the local account's self room (docs/greenfield/self-room.md §2): mints its genesis unless this device
     * holds a `VERIFIED` one, which returns null.
     *
     * @throws DagException.LocalDeviceUnconfirmed while the local device is provisional.
     */
    suspend fun ensureSelfGenesis(): DagPayload.RoomEvent?

    /**
     * Appends this account's `MemberJoin` to [roomId] with [parents] as its `prevIds`, which this device
     * need not hold: a joiner holds nothing of the room it joins. The node is stored exactly as an ingested
     * one would be (provisional `UNKNOWN` room row, orphan flag and a causal hold per missing parent), so
     * the room's history closes the holds as it arrives. With every parent held it is an ordinary chained node.
     * Returns the signed node.
     *
     * @throws IllegalArgumentException when [parents] is empty or exceeds the wire bound.
     * @throws DagException.LocalDeviceUnconfirmed while the local device is provisional.
     */
    suspend fun appendJoin(roomId: RoomId, parents: List<MessageId>): DagPayload.RoomEvent
    suspend fun ingest(payload: DagPayload): IngestResult?

    /**
     * Hot stream of stored messages whose verification state changed (never a "new message" signal).
     * Consumers use it e.g. to drop a message from the GUI when it becomes REJECTED.
     */
    val verificationStateChanges: Flow<VerificationStateChange>

    /**
     * Hot stream of the nodes [append] stored, after it returns them: the local counterpart of the inbound
     * pipeline's `ingestResults`, which never carries a local send.
     */
    val appended: Flow<DagPayload>

    /**
     * Re-verify messages currently held as PENDING that were authored by [deviceId]. Returns the
     * [VerificationStateChange] per message whose state actually changed and emits each to
     * [verificationStateChanges]. Intended to be called once the author's identity becomes known
     * (e.g. on projector `DeviceAdded`).
     */
    suspend fun reverifyPendingFor(deviceId: PeerId): List<VerificationStateChange>

    /**
     * Re-verify every PENDING message (boot-time safety net). Returns the [VerificationStateChange]
     * per message whose state actually changed and emits each to [verificationStateChanges].
     */
    suspend fun reverifyAllPending(): List<VerificationStateChange>

    /**
     * Judges every UNSUPPORTED room message again with this version's decoders (boot sweep after an
     * upgrade, docs/modules/spaces/spaces.md §C.10): one this version now reads becomes VERIFIED, PENDING or
     * REJECTED, and what was built on it may become chainable. GLOBAL is left to the global fold,
     * which re-reads every node. Returns and emits each change like [reverifyAllPending].
     */
    suspend fun reverifyAllUnsupported(): List<VerificationStateChange>
}
