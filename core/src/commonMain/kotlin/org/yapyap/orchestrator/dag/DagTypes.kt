package org.yapyap.orchestrator.dag

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry

/**
 * A stored message's verdict, assigned by the DAG engine (rooms) or the global fold (GLOBAL).
 * PENDING (author not known yet) is re-verified when the author's device becomes known.
 * UNSUPPORTED is a node the fold may read but this version cannot (an unknown event kind, an
 * unknown body version of an event, an unknown node type; docs/modules/spaces/spaces.md §C.10): stored,
 * advertised and served, never folded and never chainable, and judged again after an upgrade.
 * REJECTED is sticky: a proven forgery, or malformed bytes of a kind and version this device knows.
 */
public enum class VerificationState {
    VERIFIED,
    PENDING,
    UNSUPPORTED,
    REJECTED,
}

/**
 * Whether this device could read a stored message's body (docs/modules/message-storage.md §2). UNREADABLE is a
 * node whose body version is newer than this device knows ([DagPayload.Opaque]); it is stored and relayed
 * like any other node and becomes DECODED once an upgrade adds the decoder and the row is reprojected.
 */
public enum class DecodeState {
    DECODED,
    UNREADABLE,
}

/**
 * The room fold's verdict on a PIN node (docs/modules/spaces/spaces.md R12): whether its author was allowed to pin.
 * Pins only; an unjudged node has no value (`null`) and a pin without a verdict does not count, so there is no
 * UNRESOLVED. An INVALID node never renders and never takes part in a reaction/pin group.
 */
public enum class MessageAuthorization {
    VALID,
    INVALID,
}

internal sealed interface MessageDraft {
    data class Text(
        val text: String,
        val attachments: List<MessageAttachment> = emptyList(),
        val replyTo: MessageId? = null,
        val threadRoot: MessageId? = null,
        val threadName: String? = null,
    ) : MessageDraft
    data class GlobalEvent(val event: GlobalEventPayload) : MessageDraft

    /**
     * Room-tier admin op (MemberAdd / MemberRemove / AddAdmin / RemoveAdmin).
     * `RoomCreated` is excluded by contract — the genesis has its own engine path
     * ([DagEngine.createRoom]) because its roomId is derived, not supplied. The
     * engine rejects a smuggled `RoomCreated` here as a programming error.
     */
    data class RoomEvent(val event: RoomEventPayload) : MessageDraft

    /** This device's own join to or leave from the room's call (docs/modules/av/design.md §6.1). */
    data class Call(val change: CallChange, val boundary: Boolean) : MessageDraft

    /** This account's reaction [key] added to or removed from [target]. */
    data class Reaction(val target: MessageId, val key: String, val op: MarkOp) : MessageDraft

    /** An admin's pin or unpin of [target]. */
    data class Pin(val target: MessageId, val op: MarkOp) : MessageDraft
}

/** The two accounts of a `DIRECT` room (docs/modules/friends/friends.md §3.1), in no particular order. */
internal data class DirectPair(val first: AccountId, val second: AccountId) {
    init {
        require(first != second) { "a DIRECT room needs two distinct accounts" }
    }

    operator fun contains(account: AccountId): Boolean = account == first || account == second

    /** The pair's account that is not [account]; [account] must be one of the pair. */
    fun other(account: AccountId): AccountId = when (account) {
        first -> second
        second -> first
        else -> throw IllegalArgumentException("$account is not in the pair")
    }
}

/**
 * Genesis input for [DagEngine.createRoom]. The roomId is derived from the minted
 * genesis messageId, never supplied — mirroring
 * [RoomIds.createGenesis].
 */
internal data class RoomCreatedDraft(
    val memberAccountIds: Set<AccountId>,
    val roomName: String,
    val roomType: RoomType,
    val spaceId: SpaceId? = null,
    /** The room's owner, who must be among [memberAccountIds]; null means the author. */
    val owner: AccountId? = null,
    /** The room's initial settings. */
    val settings: List<SettingEntry> = emptyList(),
    /** Accounts banned from the start. */
    val bans: List<AccountId> = emptyList(),
) {
    init {
        require(roomType != RoomType.GLOBAL_CONTROL) { "chat rooms must not use GLOBAL_CONTROL" }
        require(roomType != RoomType.UNKNOWN) { "room type UNKNOWN is local-only" }
        require(roomType != RoomType.UNSUPPORTED) { "room type UNSUPPORTED is local-only" }
        require(roomType != RoomType.DIRECT && roomType != RoomType.SELF) {
            "a $roomType room is created only through ensureDerivedGenesis"
        }
        require(owner == null || (spaceId != null && owner in memberAccountIds)) {
            "a foreign owner is named only for a space room, and must be an initial member"
        }
    }
}

/**
 * A stored message changed verification state (e.g. PENDING -> VERIFIED/REJECTED after identity
 * arrives). Emitted on [DagEngine.verificationStateChanges] — a message-related signal that is
 * *not* a new message.
 */
internal data class VerificationStateChange(
    val messageId: MessageId,
    val roomId: RoomId,
    val fromState: VerificationState,
    val toState: VerificationState,
)

internal sealed interface IngestResult {
    val payload: DagPayload
    val closedGapMissingPrevIds: List<MessageId>
    val verificationState: VerificationState

    data class Inserted(
        override val payload: DagPayload,
        override val closedGapMissingPrevIds: List<MessageId> = emptyList(),
        override val verificationState: VerificationState = VerificationState.VERIFIED,
    ) : IngestResult

    data class BecameOrphan(
        override val payload: DagPayload,
        override val closedGapMissingPrevIds: List<MessageId> = emptyList(),
        /** Parent IDs of [payload] that are absent locally (one causal hold each). */
        val missingPrevIds: List<MessageId>,
        override val verificationState: VerificationState = VerificationState.VERIFIED,
    ) : IngestResult
}

/**
 * Domain failures of the room DAG engine. State refusals are typed values in this
 * hierarchy; generic throws stay reserved for programming errors and infrastructure failures.
 */
internal sealed class DagException(message: String) : Exception(message) {
    /**
     * The room holds messages but its chainable frontier is empty — every tip parked on
     * an open gap, unverified, or excluded by non-VERIFIED ancestry. Appending would fork
     * a second root, so nothing is written. Transient while gaps/verification resolve;
     * permanent while only REJECTED remains.
     */
    class FrontierUnavailable(val roomId: RoomId) : DagException(
        "Cannot append in room $roomId: chainable frontier is empty but the room holds messages",
    )

    /**
     * The global fold has not confirmed this device yet, so it has no account the chain holds to write as.
     * Nothing is written; it clears once the fold commits the device's own Add event.
     */
    class LocalDeviceUnconfirmed : DagException("Cannot append: the local device is not confirmed by the global chain")

    /**
     * A locally minted genesis derived a room id that already holds messages.
     * Structurally impossible under the self-certifying derivation (the id hashes
     * a fresh random message id); fail closed defensively — a second genesis
     * must never fork an existing room.
     */
    class RoomAlreadyExists(val roomId: RoomId) : DagException(
        "Cannot create room $roomId: the room already holds messages",
    )
}
