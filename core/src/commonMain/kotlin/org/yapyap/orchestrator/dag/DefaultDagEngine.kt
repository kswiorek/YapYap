package org.yapyap.orchestrator.dag

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.signature.AuthorshipOutcome
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.Gap
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Concrete [DagEngine] backed by [MessageRepository] + [CausalHoldRepository].
 *
 * Ordering model: per-room multi-parent DAG. Every new message references the room's
 * current chainable frontier (covering antichain: chainable messages no chainable
 * message references as a parent). Display order is wall-clock
 * (`createdAt`, `messageId`); causal order is recovered by walking `prevIds`
 * edges, never by a scalar clock.
 *
 * Gap model: when [ingest] receives a message with any `prevIds` entry missing from
 * the DB, the message is inserted as an orphan (`is_orphaned = 1`) with
 * `ancestry_complete = 0`, and one `causal_hold` row per missing parent records
 * `missing_prev_id`. As missing parents arrive, holds are deleted; when the last
 * hold closes, the orphan flag clears and ancestry-completeness is re-derived
 * (with a downward cascade to children).
 */
internal class DefaultDagEngine(
    private val messageRepository: MessageRepository,
    private val causalHoldRepository: CausalHoldRepository,
    private val roomRepository: RoomRepository,
    private val directRooms: DirectRooms,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val signatureProvider: SignatureProvider,
    private val cryptoProvider: CryptoProvider,
    private val clock: Clock,
) : DagEngine {

    /**
     * Serializes [append] / [ingest] read-modify-write sequences (read frontier → insert →
     * gap bookkeeping) so concurrent coroutine calls don't race on the room DAG.
     */
    private val mutex = Mutex()

    private val _verificationStateChanges = MutableSharedFlow<VerificationStateChange>(extraBufferCapacity = 64)
    override val verificationStateChanges: Flow<VerificationStateChange> = _verificationStateChanges.asSharedFlow()

    /**
     * Emits [changes] to [verificationStateChanges]. Never called from inside [mutex] so emission
     * (which can suspend) does not stall the engine lock.
     */
    private suspend fun emitVerificationChanges(changes: List<VerificationStateChange>) {
        changes.forEach { _verificationStateChanges.emit(it) }
    }

    // Emitted after the lock is released, like the verification changes.
    private val _appended = MutableSharedFlow<DagPayload>(extraBufferCapacity = 64)
    override val appended: Flow<DagPayload> = _appended.asSharedFlow()

    override suspend fun append(roomId: RoomId, draft: MessageDraft): DagPayload =
        appendLocked(roomId, draft).also { _appended.emit(it) }

    private suspend fun appendLocked(roomId: RoomId, draft: MessageDraft): DagPayload = mutex.withLock {
        if (roomId != RoomId.GLOBAL) requireLocalDeviceConfirmed()
        val senderAccountId = localIdentity.getLocalAccountId()
        val authorDeviceId = localIdentity.getLocalDeviceId()
        val createdAt = clock.now()
        val frontier = messageRepository.findRoomFrontier(roomId)
        val prevIds: List<MessageId> = if (frontier.isNotEmpty()) {
            frontier.map { it.payload.messageId }.take(MAX_WIRE_ID_LIST) // wire decode bound; surplus tips merge in later
        } else if (messageRepository.hasMessages(roomId)) {
            AppLog.warn(
                component = LogComponent.DAG,
                event = LogEvent.APPEND_REFUSED,
                message = "Append refused — room holds messages but the chainable frontier is empty",
                fields = mapOf("roomId" to roomId),
            )
            throw DagException.FrontierUnavailable(roomId)
        } else {
            emptyList()
        }
        // Rooms need same-room, complete, VERIFIED parents; GLOBAL stays presence-only.
        val parents = prevIds.mapNotNull { messageRepository.findById(it) }
            .filter { it.payload.roomId == roomId }
        val ancestryComplete = if (roomId == RoomId.GLOBAL) {
            parents.size == prevIds.size && parents.all { it.ancestryComplete }
        } else {
            parents.size == prevIds.size && parents.all {
                it.ancestryComplete && it.verificationState == VerificationState.VERIFIED
            }
        }
        val messageId = MessageId(Uuid.random())

        // Create an unsigned payload (signature is null)
        val unsignedPayload = when (draft) {
            is MessageDraft.Text -> DagPayload.Text(
                messageId = messageId,
                roomId = roomId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                prevIds = prevIds,
                createdAt = createdAt,
                text = draft.text,
                attachments = draft.attachments,
                replyTo = draft.replyTo,
                threadRoot = draft.threadRoot,
                threadName = draft.threadName,
            )

            is MessageDraft.Call -> DagPayload.Call(
                messageId = messageId,
                roomId = roomId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                prevIds = prevIds,
                createdAt = createdAt,
                change = draft.change,
                boundary = draft.boundary,
            )

            is MessageDraft.Reaction -> DagPayload.Reaction(
                messageId = messageId,
                roomId = roomId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                prevIds = prevIds,
                createdAt = createdAt,
                target = draft.target,
                key = draft.key,
                op = draft.op,
            )

            is MessageDraft.Pin -> DagPayload.Pin(
                messageId = messageId,
                roomId = roomId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                prevIds = prevIds,
                createdAt = createdAt,
                target = draft.target,
                op = draft.op,
            )

            is MessageDraft.GlobalEvent -> DagPayload.GlobalEvent(
                messageId = messageId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                prevIds = prevIds,
                createdAt = createdAt,
                eventBytes = draft.event.encode(),
            )

            is MessageDraft.RoomEvent -> {
                // Genesis has its own path (the roomId is derived, not supplied).
                require(draft.event !is RoomEventPayload.RoomCreated) {
                    "RoomCreated must be appended via createRoom, never append"
                }
                DagPayload.RoomEvent(
                    messageId = messageId,
                    roomId = roomId,
                    senderAccountId = senderAccountId,
                    authorDeviceId = authorDeviceId,
                    prevIds = prevIds,
                    createdAt = createdAt,
                    eventBytes = draft.event.encode(),
                )
            }
        }

        // Get the bytes to sign (without the signature field)
        val bytesToSign = unsignedPayload.encodeForAuthorSigning()

        // Sign the bytes and create the final payload
        val payload = unsignedPayload.withSignature(signatureProvider.sign(bytesToSign))

        val inserted =
            messageRepository.insert(payload, isOrphaned = false, ancestryComplete, VerificationState.VERIFIED)
        if (!inserted) {
            AppLog.warn(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_INSERT_CONFLICT,
                message = "Message insert ignored — duplicate message_id",
                fields = mapOf("messageId" to messageId, "roomId" to roomId),
            )
        } else {
            AppLog.debug(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_APPENDED,
                message = "Message appended to room DAG",
                fields = mapOf(
                    "messageId" to messageId,
                    "roomId" to roomId,
                    "prevIds" to prevIds,
                ),
            )
        }

        payload
    }

    override suspend fun createRoom(draft: RoomCreatedDraft): DagPayload.RoomEvent = mutex.withLock {
        require(draft.roomType != RoomType.DIRECT) { "a DIRECT room is created only through ensureDirectGenesis" }
        requireLocalDeviceConfirmed()
        val senderAccountId = localIdentity.getLocalAccountId()
        val authorDeviceId = localIdentity.getLocalDeviceId()
        val createdAt = clock.now()
        val messageId = MessageId(Uuid.random())
        // Deterministic member order for canonical encoding.
        val event = RoomEventPayload.RoomCreated(
            initialMemberIds = draft.memberAccountIds.sortedBy { it.id },
            roomName = draft.roomName,
            roomType = draft.roomType,
            spaceId = draft.spaceId,
            owner = draft.owner,
            settings = draft.settings,
            bans = draft.bans,
        )
        val unsignedPayload = RoomIds.createGenesis(
            crypto = cryptoProvider,
            genesisMessageId = messageId,
            senderAccountId = senderAccountId,
            authorDeviceId = authorDeviceId,
            createdAt = createdAt,
            event = event,
        )
        val roomId = unsignedPayload.roomId
        if (messageRepository.hasMessages(roomId)) {
            val error = DagException.RoomAlreadyExists(roomId)
            AppLog.error(
                component = LogComponent.DAG,
                event = LogEvent.APPEND_REFUSED,
                message = "Room creation refused — derived room already holds messages (second genesis)",
                fields = mapOf("roomId" to roomId),
                throwable = error,
            )
            throw error
        }
        // The rooms row must exist before the message insert (messages.room_id FK).
        roomRepository.ensureRoomExists(roomId, draft.roomType, draft.roomName)
        val payload = unsignedPayload.withSignature(
            signatureProvider.sign(unsignedPayload.encodeForAuthorSigning()),
        )
        val inserted = messageRepository.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            VerificationState.VERIFIED,
        )
        if (!inserted) {
            AppLog.warn(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_INSERT_CONFLICT,
                message = "Room genesis insert ignored — duplicate message_id",
                fields = mapOf("messageId" to messageId, "roomId" to roomId),
            )
        } else {
            AppLog.debug(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_APPENDED,
                message = "Room genesis appended",
                fields = mapOf("messageId" to messageId, "roomId" to roomId),
            )
        }
        payload
    }

    override suspend fun ensureDirectGenesis(other: AccountId): DagPayload.RoomEvent? = mutex.withLock {
        requireLocalDeviceConfirmed()
        val local = localIdentity.getLocalAccountId()
        mintDerivedGenesis(RoomIds.directRoomId(cryptoProvider, local, other), RoomType.DIRECT) {
            RoomEventPayload.RoomCreated(
                initialMemberIds = listOf(local, other).sortedBy { it.id },
                roomName = "",
                roomType = RoomType.DIRECT,
                spaceId = null,
            )
        }
    }

    override suspend fun ensureSelfGenesis(): DagPayload.RoomEvent? = mutex.withLock {
        requireLocalDeviceConfirmed()
        val roomId = RoomIds.selfRoomId(cryptoProvider, localIdentity.getLocalAccountId())
        mintDerivedGenesis(roomId, RoomType.SELF) { RoomEventPayload.SelfRoomCreated() }
    }

    /**
     * Stores a genesis with [event] in [roomId], whose id comes from its members, unless a `VERIFIED` one is held (null).
     * Caller holds [mutex].
     */
    private suspend fun mintDerivedGenesis(
        roomId: RoomId,
        type: RoomType,
        event: () -> RoomEventPayload,
    ): DagPayload.RoomEvent? {
        if (messageRepository.hasVerifiedGenesis(roomId)) return null
        val unsigned = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = localIdentity.getLocalAccountId(),
            authorDeviceId = localIdentity.getLocalDeviceId(),
            prevIds = emptyList(),
            createdAt = clock.now(),
            eventBytes = event().encode(),
        )
        val payload = unsigned.withSignature(signatureProvider.sign(unsigned.encodeForAuthorSigning()))
        // A provisional UNKNOWN row (orphans held before any genesis) keeps its type until the fold commits.
        roomRepository.ensureRoomExists(roomId, type, "")
        messageRepository.insert(payload, isOrphaned = false, ancestryComplete = true, VerificationState.VERIFIED)
        AppLog.debug(
            component = LogComponent.DAG,
            event = LogEvent.MESSAGE_APPENDED,
            message = "Derived room genesis appended",
            fields = mapOf("messageId" to payload.messageId, "roomId" to roomId, "type" to type),
        )
        return payload
    }

    override suspend fun appendJoin(roomId: RoomId, parents: List<MessageId>): DagPayload.RoomEvent {
        require(roomId != RoomId.GLOBAL) { "GLOBAL is joined through its account events, not a room join" }
        require(parents.isNotEmpty()) { "a join names the parents it saw" }
        require(parents.size <= MAX_WIRE_ID_LIST) { "a join names at most $MAX_WIRE_ID_LIST parents" }
        return mutex.withLock {
            requireLocalDeviceConfirmed()
            val unsigned = DagPayload.RoomEvent(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = localIdentity.getLocalAccountId(),
                authorDeviceId = localIdentity.getLocalDeviceId(),
                prevIds = parents,
                createdAt = clock.now(),
                eventBytes = RoomEventPayload.MemberJoin().encode(),
            )
            val payload = unsigned.withSignature(signatureProvider.sign(unsigned.encodeForAuthorSigning()))
            store(payload, VerificationState.VERIFIED)
            payload
        }
    }

    /**
     * Until the global fold confirms this device it writes as an account the chain may not hold (a device added to
     * an existing account runs on a stand-in), so nothing it would sign in a room could ever verify elsewhere.
     * GLOBAL is gated by its single writer, the global projector, which lets the genesis through.
     */
    private suspend fun requireLocalDeviceConfirmed() {
        if (!identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())) return
        AppLog.warn(
            component = LogComponent.DAG,
            event = LogEvent.APPEND_REFUSED,
            message = "Append refused — the local device is not confirmed by the global chain yet",
        )
        throw DagException.LocalDeviceUnconfirmed()
    }

    override suspend fun ingest(payload: DagPayload): IngestResult? = mutex.withLock {
        // Dedup: if we already have this message, treat as already-inserted (no new gaps closed).
        if (messageRepository.findById(payload.messageId) != null) {
            AppLog.debug(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_DEDUPED,
                message = "Ingested duplicate message — already present",
                fields = mapOf("messageId" to payload.messageId, "roomId" to payload.roomId),
            )
            return@withLock null
        }
        store(payload, classifyVerification(payload))
    }

    /**
     * Stores [payload] with [state], the shared body of [ingest] and [appendJoin]: the provisional room row,
     * the orphan flag and ancestry completeness, the causal hold per missing parent, and the gaps the
     * arrival closes. Null when the insert hit a duplicate message id. Caller holds [mutex].
     */
    private suspend fun store(payload: DagPayload, state: VerificationState): IngestResult? {
        // Provisional room row for pre-genesis orphans: unblocks the messages.room_id
        // FK so sync can run before the genesis lands. GLOBAL is boot-seeded; the
        // projector merge overwrites the UNKNOWN placeholder on genesis commit.
        if (payload.roomId != RoomId.GLOBAL) {
            roomRepository.ensureRoomExists(payload.roomId, RoomType.UNKNOWN, "")
        }

        // Cross-room prevId counts as missing.
        val presentParents = payload.prevIds.mapNotNull { messageRepository.findById(it) }
            .filter { it.payload.roomId == payload.roomId }
        val presentIds = presentParents.map { it.payload.messageId }.toSet()
        val missingPrevIds = payload.prevIds.filter { it !in presentIds }
        val isOrphaned = missingPrevIds.isNotEmpty()
        // GLOBAL ingests provisional false; the fold promotes it.
        val ancestryComplete = payload.roomId != RoomId.GLOBAL && !isOrphaned && presentParents.all {
            it.ancestryComplete && it.verificationState == VerificationState.VERIFIED
        }

        val inserted = messageRepository.insert(payload, isOrphaned, ancestryComplete, state)
        if (!inserted) {
            AppLog.warn(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_INSERT_CONFLICT,
                message = "Message ingest ignored — duplicate message_id",
                fields = mapOf("messageId" to payload.messageId, "roomId" to payload.roomId),
            )
            return null
        }

        // Gap closure: check if any existing orphans were waiting for THIS message as a parent.
        val closedGaps = closeGapsFor(payload.messageId)

        // Gap creation: for each missing parent, record a causal_hold.
        if (isOrphaned) {
            for (missing in missingPrevIds) {
                causalHoldRepository.insert(
                    gapId = Uuid.random(),
                    missingPrevId = missing,
                    orphanedMessageId = payload.messageId,
                    detectedTimestamp = clock.now(),
                )
            }
            AppLog.debug(
                component = LogComponent.DAG,
                event = LogEvent.GAP_DETECTED,
                message = "Message ingested as orphan — gaps recorded",
                fields = mapOf(
                    "messageId" to payload.messageId,
                    "roomId" to payload.roomId,
                    "missingPrevIds" to missingPrevIds,
                ),
            )
        } else {
            AppLog.debug(
                component = LogComponent.DAG,
                event = LogEvent.MESSAGE_INGESTED,
                message = "Message ingested successfully",
                fields = mapOf(
                    "messageId" to payload.messageId,
                    "roomId" to payload.roomId,
                    "closedGaps" to closedGaps.size,
                    "verificationState" to state,
                ),
            )
        }

        return if (isOrphaned) {
            IngestResult.BecameOrphan(
                payload = payload,
                closedGapMissingPrevIds = closedGaps,
                missingPrevIds = missingPrevIds,
                verificationState = state,
            )
        } else {
            IngestResult.Inserted(
                payload = payload,
                closedGapMissingPrevIds = closedGaps,
                verificationState = state,
            )
        }
    }

    private suspend fun classifyVerification(payload: DagPayload): VerificationState {
        if (payload.roomId == RoomId.GLOBAL) {
            return VerificationState.PENDING
        }
        // A relay never authors room content (docs/modules/headless/plan.md §5): a stolen relay cannot post as its owner.
        // An author not known yet stays PENDING below and is judged again once its AddDevice folds.
        if (identityReader.getDeviceType(payload.authorDeviceId) == DeviceType.HEADLESS) {
            return VerificationState.REJECTED
        }
        val structural = structuralCheck(payload)
        if (structural == VerificationState.REJECTED) return structural
        val authorship = when (signatureProvider.classifyMessageAuthorship(
            accountId = payload.senderAccountId,
            authorDeviceId = payload.authorDeviceId,
            signedBytes = payload.signedBytes(),
            signature = payload.authorSignature,
        )) {
            AuthorshipOutcome.VALID -> VerificationState.VERIFIED
            AuthorshipOutcome.INVALID -> VerificationState.REJECTED
            AuthorshipOutcome.UNKNOWN_AUTHOR -> VerificationState.PENDING
        }
        // The header and signature of an unreadable node are readable: a forgery stays REJECTED and an
        // unknown author PENDING; only an authentic node waits as UNSUPPORTED.
        return if (structural == VerificationState.UNSUPPORTED && authorship == VerificationState.VERIFIED) {
            structural
        } else {
            authorship
        }
    }

    /**
     * Message-local structural rules (§3): a node in a `DIRECT` room by an account outside its pair is
     * `REJECTED` first (docs/modules/friends/friends.md §3.5); a node the room fold may read but this version cannot
     * is `UNSUPPORTED` (docs/modules/spaces/spaces.md §C.10) — before any other rule, since a genesis of a
     * newer kind cannot be judged either; only `RoomCreated` and `SelfRoomCreated` may claim genesis position, a known
     * kind's bytes must decode, and its `roomId` must match the self-certifying derivation (the pair's, for a
     * `DIRECT` genesis). A non-genesis `RoomCreated` fails the genesis-hash derivation on its own; a `DIRECT` one is
     * refused by its shape check. Returns
     * `REJECTED` (final), `UNSUPPORTED` (final once authorship holds), or null when authorship decides.
     */
    private suspend fun structuralCheck(payload: DagPayload): VerificationState? {
        // A DM's membership is fixed by its id: a node by anyone outside the pair is a forgery of any kind
        // (docs/modules/friends/friends.md §3.5), judged from the header and the pair directory alone.
        directRooms.pairOf(payload.roomId)?.let { pair ->
            if (payload.senderAccountId !in pair) return VerificationState.REJECTED
        }
        // So is a node in a self room by anyone but its account (docs/greenfield/self-room.md §2).
        directRooms.selfOwnerOf(payload.roomId)?.let { owner ->
            if (payload.senderAccountId != owner) return VerificationState.REJECTED
        }
        if (payload is DagPayload.Opaque && payload.foldRelevant) return VerificationState.UNSUPPORTED
        if (payload !is DagPayload.RoomEvent) {
            return if (payload.prevIds.isEmpty()) VerificationState.REJECTED else null
        }
        val event = try {
            payload.decodeEvent()
        } catch (_: RuntimeException) {
            return VerificationState.REJECTED
        }
        if (event is RoomEventPayload.Unknown) return VerificationState.UNSUPPORTED
        if (event is RoomEventPayload.RelationSet && event.value == RelationValue.UNSUPPORTED) {
            return VerificationState.UNSUPPORTED
        }
        if (event is RoomEventPayload.SelfRoomCreated) {
            val holds = payload.prevIds.isEmpty() &&
                    RoomIds.selfRoomId(cryptoProvider, payload.senderAccountId) == payload.roomId
            return if (holds) null else VerificationState.REJECTED
        }
        if (event !is RoomEventPayload.RoomCreated && payload.prevIds.isEmpty()) {
            return VerificationState.REJECTED
        }
        if (event is RoomEventPayload.RoomCreated) {
            val derivationHolds = if (event.roomType == RoomType.DIRECT) {
                isValidDirectGenesis(payload, event)
            } else {
                RoomIds.derive(cryptoProvider, payload) == payload.roomId
            }
            if (!derivationHolds) return VerificationState.REJECTED
        }
        return null
    }

    /**
     * A `DIRECT` genesis (docs/modules/friends/friends.md §3.3): no parents, exactly two distinct members, its author among them, no space,
     * owner, settings or bans, and the pair's own id. Its id comes from the pair, not from the genesis bytes.
     */
    private suspend fun isValidDirectGenesis(
        payload: DagPayload.RoomEvent,
        event: RoomEventPayload.RoomCreated
    ): Boolean {
        if (payload.prevIds.isNotEmpty()) return false
        val members = event.initialMemberIds
        if (members.size != 2 || members[0] == members[1]) return false
        if (payload.senderAccountId !in members) return false
        if (event.spaceId != null || event.owner != null || event.settings.isNotEmpty() || event.bans.isNotEmpty()) {
            return false
        }
        return RoomIds.directRoomId(cryptoProvider, members[0], members[1]) == payload.roomId
    }

    override suspend fun reverifyPendingFor(deviceId: PeerId): List<VerificationStateChange> {
        val changes = mutex.withLock {
            messageRepository.findPendingByAuthor(deviceId).mapNotNull { reverify(it) }
        }
        emitVerificationChanges(changes)
        return changes
    }

    override suspend fun reverifyAllPending(): List<VerificationStateChange> {
        val changes = mutex.withLock {
            messageRepository.findAllPending().mapNotNull { reverify(it) }
        }
        emitVerificationChanges(changes)
        return changes
    }

    override suspend fun reverifyAllUnsupported(): List<VerificationStateChange> {
        val changes = mutex.withLock {
            messageRepository.findAllUnsupportedInRooms().mapNotNull { reverify(it) }
        }
        emitVerificationChanges(changes)
        return changes
    }

    /**
     * Re-evaluates a stored [org.yapyap.orchestrator.store.StoredMessage] under current identity
     * state. Returns a [VerificationStateChange] only if its state actually changed, otherwise null
     * (nothing to report). Caller is responsible for emitting and for holding [mutex].
     */
    private suspend fun reverify(row: StoredMessage): VerificationStateChange? {
        val payload = row.payload
        val newState = classifyVerification(payload)
        if (newState == row.verificationState) return null

        messageRepository.updateVerificationState(payload.messageId, newState)
        // Children born incomplete off a PENDING or UNSUPPORTED parent may now complete (rooms only).
        if (newState == VerificationState.VERIFIED &&
            payload.roomId != RoomId.GLOBAL
        ) {
            val refreshed = mutableSetOf<MessageId>()
            refreshAncestryDown(payload.messageId, refreshed)
            // The node's own flag was already set at ingest, so only its children need the cascade.
            for (child in messageRepository.findChildrenInRoom(payload.messageId, payload.roomId)) {
                refreshAncestryDown(child.payload.messageId, refreshed)
            }
        }
        return VerificationStateChange(
            messageId = payload.messageId,
            roomId = payload.roomId,
            fromState = row.verificationState,
            toState = newState,
        )
    }

    /**
     * Closes holds for [arrivedMessageId] where orphan.room == arrived.room.
     * Cross-room holds stay open.
     */
    private suspend fun closeGapsFor(
        arrivedMessageId: MessageId,
    ): List<MessageId> {
        val holds = causalHoldRepository.findByMissingPrevId(arrivedMessageId)
        if (holds.isEmpty()) return emptyList()
        val arrivedRow = messageRepository.findById(arrivedMessageId) ?: return emptyList()
        val arrivedRoom = arrivedRow.payload.roomId
        val matching = mutableListOf<Gap>()
        val nonMatching = mutableListOf<Gap>()
        for (hold in holds) {
            val orphan = messageRepository.findById(hold.orphanedMessageId)
            if (orphan != null && orphan.payload.roomId == arrivedRoom) {
                matching.add(hold)
            } else {
                nonMatching.add(hold)
            }
        }
        if (matching.isEmpty()) return emptyList()
        // Delete-all then re-insert the cross-room holds (serialized by the mutex).
        causalHoldRepository.deleteByMissingPrevId(arrivedMessageId)
        for (hold in nonMatching) {
            causalHoldRepository.insert(
                gapId = hold.gapId,
                missingPrevId = hold.missingPrevId,
                orphanedMessageId = hold.orphanedMessageId,
                detectedTimestamp = hold.detectedTimestamp,
            )
        }

        val refreshed = mutableSetOf<MessageId>()
        for (hold in matching) {
            refreshAncestryDown(hold.orphanedMessageId, refreshed)
        }

        AppLog.info(
            component = LogComponent.DAG,
            event = LogEvent.GAP_CLOSED,
            message = "Gaps closed by arriving message",
            fields = mapOf(
                "arrivedMessageId" to arrivedMessageId,
                "closedOrphanCount" to matching.size,
            ),
        )

        return matching.map { it.missingPrevId }
    }

    /** Clears orphan flags; in rooms also promotes the flag false->true and cascades. */
    private suspend fun refreshAncestryDown(
        messageId: MessageId,
        refreshed: MutableSet<MessageId>,
    ) {
        if (!refreshed.add(messageId)) return
        val row = messageRepository.findById(messageId) ?: return

        if (row.isOrphaned && causalHoldRepository.countByOrphan(messageId) == 0L) {
            messageRepository.updateOrphanedFlag(messageId, isOrphaned = false)
        }

        if (row.payload.roomId == RoomId.GLOBAL) {
            // Fold owns the flag in GLOBAL; still recurse for orphan-clearing only.
            for (child in messageRepository.findChildrenInRoom(messageId, row.payload.roomId)) {
                refreshAncestryDown(child.payload.messageId, refreshed)
            }
            return
        }

        val presentParents = row.payload.prevIds.mapNotNull { messageRepository.findById(it) }
            .filter { it.payload.roomId == row.payload.roomId }
        val complete = presentParents.size == row.payload.prevIds.size &&
                presentParents.all {
                    it.ancestryComplete && it.verificationState == VerificationState.VERIFIED
                }
        if (complete && !row.ancestryComplete) {
            messageRepository.updateAncestryComplete(messageId, complete = true)
            for (child in messageRepository.findChildrenInRoom(messageId, row.payload.roomId)) {
                refreshAncestryDown(child.payload.messageId, refreshed)
            }
        }
    }
}