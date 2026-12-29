package org.yapyap.orchestrator.fold.room

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DerivedRoom
import org.yapyap.orchestrator.dag.DerivedRooms
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.graph.ancestorClosures
import org.yapyap.orchestrator.fold.graph.canonicalOrder
import org.yapyap.orchestrator.fold.graph.childAdjacency
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.metadata.admittedFields
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.space.RoomSettingEntries
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataReplacement
import org.yapyap.orchestrator.store.RoomFoldCommit
import org.yapyap.orchestrator.store.RoomFoldStore
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.SpaceCommit
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.orchestrator.sync.audienceOf
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.routing.router.MessageCarrier

/**
 * Committed fold diff of one chat room. Consumers: the GUI (member list + the §3
 * removal banner, which re-query the projection on these changes), the space reconciler,
 * the message windows, future fan-out.
 */
internal sealed interface RoomStateChange {
    val roomId: RoomId

    /** Genesis commit: the room row is real (the GUI stops filtering it as UNKNOWN). */
    data class RoomCommitted(
        override val roomId: RoomId,
        val name: String,
        val roomType: RoomType,
    ) : RoomStateChange

    /**
     * An account entered `ACTIVE`. [admission] is the node that admitted it and the accounts that authorised that;
     * null only for a row that lands already `REMOVED` (the added-then-removed pair). [previousRemovalNodeId] is the
     * node at which the account's previous membership ended (its row's boundary before this commit), null when it
     * never held `READ` here.
     */
    data class MemberAdded(
        override val roomId: RoomId,
        val accountId: AccountId,
        val admission: MemberAdmission?,
        val previousRemovalNodeId: MessageId?,
    ) : RoomStateChange

    /** An account left `ACTIVE`: removed, banned, returned to invited, or its row is gone. */
    data class MemberRemoved(override val roomId: RoomId, val accountId: AccountId) : RoomStateChange

    /** Role transitions, including handover (successor → OWNER) — never on removed rows. */
    data class MemberRoleChanged(
        override val roomId: RoomId,
        val accountId: AccountId,
        val role: RoomMemberRole,
    ) : RoomStateChange

    /** The room fold changed the validity of one or more pins: their marks must be read again. */
    data class AuthorizationChanged(override val roomId: RoomId) : RoomStateChange

    /**
     * Any member's access bits, extra bits or `READ` boundary, any non-`READ` boundary, or the room's settings
     * changed against the last commit: what a node renders, or who may act, may differ now. A room's first commit
     * after boot announces itself this way when it claims a space.
     */
    data class AccessChanged(override val roomId: RoomId) : RoomStateChange

    /**
     * A control room's catalog, metadata, settings or membership changed, or the control room committed for the
     * first time after boot. [roomId] is the control room.
     */
    data class SpaceChanged(val spaceId: SpaceId) : RoomStateChange {
        override val roomId: RoomId get() = spaceId.roomId
    }

    /** A `DIRECT` room's relation changed against the last commit (docs/modules/friends/friends.md §4.2). */
    data class RelationChanged(override val roomId: RoomId) : RoomStateChange

    /** The settings in the local account's self room were committed anew or changed (docs/modules/self-room.md §3). */
    data class AccountSettingsChanged(override val roomId: RoomId) : RoomStateChange
}

/**
 * Sole writer of chain-derived room state: the `rooms` row and its settings, `room_members` with their access
 * bits, the access boundaries, and for control rooms the space catalog and the space and room metadata. Folds each
 * room over the engine-filtered order (`VERIFIED` ∧ stored flag — docs/modules/room events.md §4) on ingest, reverify,
 * GLOBAL-commit and boot triggers.
 *
 * Writes zero verdicts and zero flags: the engine owns both columns in rooms (single
 * writer — a fold-written flag would ping-pong against the reverify hooks, §3).
 * Deferral lives here: rows for accounts not yet in `accounts` wait for a later
 * fold (the `account_id` FK stays).
 */
internal interface RoomEventProjector {
    val stateChanges: Flow<RoomStateChange>

    /**
     * The joins [publishMemberJoin] stored, emitted once each after the node is stored and pushed. A join skips the
     * inbound pipeline, so its missing parents file no sync rows by themselves; the sync coordinator collects this
     * flow to ask for them (the projector cannot call it: sync is built from [stateChanges]).
     */
    val publishedJoins: Flow<PublishedJoin>

    /**
     * The node by which [account] last became an `ACTIVE` member of [roomId], or null while it is none. Waits for the
     * boot sweep, before which no room is folded.
     */
    suspend fun admissionOf(roomId: RoomId, account: AccountId): MessageId?

    /**
     * Starts the boot sweep + collectors. [onBootProgress] reports the boot sweep
     * as (roomsDone, roomsTotal); later triggers don't report.
     */
    fun start(
        scope: CoroutineScope,
        onBootProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    )
    suspend fun stop()

    /**
     * Local publish path (mirrors `DefaultGlobalEventProjector.publish`): engine
     * append → synchronous fold + commit → broadcast to the folded ACTIVE
     * members. Authorization is never checked here — the services own the
     * refusals; the fold ignores invalid events regardless. Every publish returns the appended
     * node's id, which a caller may cite as the `cause` of a later event.
     *
     * The admin events take an optional [cause]: the control-room node they execute (the reconciler's
     * stale-view check reads it).
     */
    suspend fun publishRoomCreated(draft: RoomCreatedDraft): RoomId

    /** Creates a space: a `SPACE_CONTROL` room whose only member is the author, through the engine's genesis path. */
    suspend fun publishSpaceCreated(name: String): SpaceId
    suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId, cause: MessageId? = null): MessageId
    suspend fun publishMemberRemove(
        roomId: RoomId,
        targetAccountId: AccountId,
        successorAccountId: AccountId? = null,
        cause: MessageId? = null,
    ): MessageId

    suspend fun publishAddAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId? = null): MessageId
    suspend fun publishRemoveAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId? = null): MessageId

    /** Invites [targetAccountId]; the node is never pushed to the invitee (an invitation travels as a space offer). */
    suspend fun publishMemberInvite(roomId: RoomId, targetAccountId: AccountId, cause: MessageId? = null): MessageId

    /** Bans [targetAccountId] and pushes the node to them too, so their client learns of it. */
    suspend fun publishMemberBan(roomId: RoomId, targetAccountId: AccountId, cause: MessageId? = null): MessageId
    suspend fun publishMemberUnban(roomId: RoomId, targetAccountId: AccountId, cause: MessageId? = null): MessageId
    suspend fun publishSetAccess(
        roomId: RoomId,
        targetAccountId: AccountId,
        extraBits: Set<AccessBit>,
        cause: MessageId? = null,
    ): MessageId

    suspend fun publishSetting(roomId: RoomId, setting: SettingEntry, cause: MessageId? = null): MessageId

    /**
     * The local account joins the space room [roomId] (a linked room or a control room) having seen [parents], which
     * this device need not hold. The node is pushed to every device of each of [candidates] (the joiner has no member
     * list yet) as well as the folded members, at most [MAX_WIRE_ID_LIST] of them. Pushing the room's history back
     * to the joiner is primary; the node is stored without passing the inbound pipeline, so the missing parents are
     * announced on [publishedJoins], where the sync coordinator asks the candidates for them as the backup.
     */
    suspend fun publishMemberJoin(roomId: RoomId, parents: List<MessageId>, candidates: Set<AccountId>): MessageId

    /** The control-room events of a space. The metadata ones push changed hot media to the control room's members. */
    suspend fun publishSpaceMetadata(spaceId: SpaceId, entries: List<MetadataEntry>, media: List<MediaEntry>): MessageId
    suspend fun publishSpaceRoomLink(spaceId: SpaceId, roomId: RoomId, roomType: RoomType): MessageId
    suspend fun publishSpaceRoomAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>,
    ): MessageId

    suspend fun publishSpaceRoomSetting(spaceId: SpaceId, roomId: RoomId, setting: SettingEntry): MessageId

    /** The custom-role events of a space's control room; [roleId] is the author's random id, never reused. */
    suspend fun publishRoleCreated(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>): MessageId
    suspend fun publishRoleMetadata(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>): MessageId
    suspend fun publishRoleAssign(spaceId: SpaceId, account: AccountId, roleId: RoleId): MessageId
    suspend fun publishRoleUnassign(spaceId: SpaceId, account: AccountId, roleId: RoleId): MessageId
    suspend fun publishRoleDeleted(spaceId: SpaceId, roleId: RoleId): MessageId
    suspend fun publishSpaceRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ): MessageId

    /**
     * Pins or unpins [target]: the pin is an admin-gated room act, so it takes the same path as the admin
     * events — append, fold (which judges it and writes its `authorization`), broadcast.
     */
    suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp): MessageId

    /**
     * Writes the local account's [value] in the DM [roomId] (docs/modules/friends/friends.md §4.2), after [ensureDerivedRoom].
     * The broadcast reads the folded `ACTIVE` members, so a block reaches only the author's own devices: the blocked
     * account never learns of it.
     */
    suspend fun publishRelation(roomId: RoomId, value: RelationValue): MessageId

    /** Writes [settings] into the local account's self room, readied as [ensureDerivedRoom] does. */
    suspend fun publishAccountSettings(settings: List<AccountSetting>, initial: Boolean): MessageId

    /**
     * Readies the DM or self room [roomId] for a write by the local account (docs/modules/friends/friends.md §3.3): when
     * this device holds no genesis for it, mints one, folds it and sends it to its members, so the write that follows
     * lands on a folded room and reaches them. Nothing for a room whose id does not come from the local account.
     * Throws `DagException.LocalDeviceUnconfirmed` while this device is provisional.
     */
    suspend fun ensureDerivedRoom(roomId: RoomId)
}

/** What a room's genesis says of its `rooms` row. */
private data class RoomOrigin(val name: String, val type: RoomType, val spaceId: SpaceId?)

internal class DefaultRoomEventProjector(
    private val pipeline: InboundMessagePipeline,
    private val dagEngine: DagEngine,
    private val globalEventProjector: GlobalEventProjector,
    private val messageRepository: MessageRepository,
    private val roomRepository: RoomRepository,
    private val foldStore: RoomFoldStore,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val cryptoProvider: CryptoProvider,
    private val messageCarrier: MessageCarrier,
    private val mediaPush: MediaPush,
    private val config: StateFlow<OrchestratorConfig>,
    private val derivedRooms: DerivedRooms,
) : RoomEventProjector {

    private val changeStream = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 64)
    override val stateChanges: Flow<RoomStateChange> = changeStream.asSharedFlow()

    private val joinStream = MutableSharedFlow<PublishedJoin>(extraBufferCapacity = 64)
    override val publishedJoins: Flow<PublishedJoin> = joinStream.asSharedFlow()

    /** Per-room fold serialization (§5): one room's fold never blocks another's. */
    private val mapMutex = Mutex()
    private val roomMutexes = HashMap<RoomId, Mutex>()

    /** Last committed projection per room (committed rows only — deferred rows excluded). */
    private val lastCommits = HashMap<RoomId, RoomFoldOutput>()

    /** Completes when the boot sweep has folded every room, or gave up. */
    private val bootSwept = CompletableDeferred<Unit>()

    override suspend fun admissionOf(roomId: RoomId, account: AccountId): MessageId? {
        bootSwept.await()
        return mapMutex.withLock { lastCommits[roomId] }?.members?.get(account)?.admission?.nodeId
    }

    private var collectJob: Job? = null
    private var scope: CoroutineScope? = null

    override fun start(
        scope: CoroutineScope,
        onBootProgress: (done: Int, total: Int) -> Unit,
    ) {
        this.scope = scope
        if (collectJob?.isActive == true) return
        // Boot fold: sweep all chat rooms (idempotent full re-fold per room), control rooms first so a catalog
        // exists before the rooms it links commit. After an upgrade, nodes this device could not read are
        // judged again first (docs/modules/spaces/spaces.md §C.10), so the re-fold reads their new verdicts.
        scope.launch {
            try {
                dagEngine.reverifyAllUnsupported()
                val rooms = chatRoomsControlFirst()
                rooms.forEachIndexed { index, roomId ->
                    foldAndCommit(roomId, BOOT_TRIGGER)
                    onBootProgress(index + 1, rooms.size)
                }
            } finally {
                bootSwept.complete(Unit)
            }
        }
        collectJob = scope.launch {
            launch {
                // Room insert (orphan creation included) and gap closure: the closing
                // message's ingest is the trigger; a full re-fold reads fresh flags.
                pipeline.ingestResults.collect { result ->
                    val roomId = result.payload.roomId
                    if (roomId != RoomId.GLOBAL) foldAndCommit(roomId, "ingest")
                }
            }
            launch {
                // Reverify flips PENDING first (engine mutex, before emit): a fold
                // reading a stale PENDING just gives no shadow effect until this
                // trigger recomputes.
                dagEngine.verificationStateChanges.collect { change ->
                    if (change.roomId != RoomId.GLOBAL) foldAndCommit(change.roomId, "reverify")
                }
            }
            launch {
                // GLOBAL commits land deferred member rows: sweep every chat room.
                globalEventProjector.stateChanges.collect {
                    for (roomId in chatRoomsControlFirst()) foldAndCommit(roomId, "global-commit")
                }
            }
        }
    }

    /** Every chat room, control rooms first, so a space's catalog is committed before the rooms it links. */
    private suspend fun chatRoomsControlFirst(): List<RoomId> {
        val control = roomRepository.controlRoomIds()
        return control + roomRepository.allChatRoomIds().filter { it !in control }
    }

    override suspend fun stop() {
        collectJob?.cancel()
        collectJob = null
        scope = null
    }

    override suspend fun publishRoomCreated(draft: RoomCreatedDraft): RoomId {
        val node = dagEngine.createRoom(draft)
        foldAndCommit(node.roomId, "publish")
        // The folded ACTIVE set is the genesis member list — the common path
        // reaches everyone who must discover the room. No courtesy leg needed.
        broadcast(node.roomId, listOf(node))
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.MESSAGE_APPENDED,
            message = "Room genesis published",
            fields = mapOf("roomId" to node.roomId),
        )
        return node.roomId
    }

    override suspend fun publishSpaceCreated(name: String): SpaceId {
        val author = localIdentity.getLocalAccountId()
        // A control room carries no content: its members only read, so no bit beyond READ is a default.
        val noContent = listOf(RoomSettingEntries.defaultBits(emptySet()))
        return SpaceId(
            publishRoomCreated(RoomCreatedDraft(setOf(author), name, RoomType.SPACE_CONTROL, settings = noContent)),
        )
    }

    override suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        publishEvent(roomId, RoomEventPayload.MemberAdd(targetAccountId, cause), mapOf("target" to targetAccountId))

    override suspend fun publishMemberRemove(
        roomId: RoomId,
        targetAccountId: AccountId,
        successorAccountId: AccountId?,
        cause: MessageId?,
    ): MessageId =
    // The fold just excluded the target from the ACTIVE fan-out — push the removal node to them directly
        // so their client can flip its own row instead of going silently stale (docs/modules/room events.md §6).
        publishEvent(
            roomId,
            RoomEventPayload.MemberRemove(targetAccountId, successorAccountId, cause),
            mapOf("target" to targetAccountId),
        ) { node -> targetAccountId to node }

    override suspend fun publishAddAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        publishEvent(roomId, RoomEventPayload.AddAdmin(targetAccountId, cause), mapOf("target" to targetAccountId))

    override suspend fun publishRemoveAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        publishEvent(roomId, RoomEventPayload.RemoveAdmin(targetAccountId, cause), mapOf("target" to targetAccountId))

    override suspend fun publishMemberInvite(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        publishEvent(roomId, RoomEventPayload.MemberInvite(targetAccountId, cause), mapOf("target" to targetAccountId))

    override suspend fun publishMemberBan(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        // Like a removal, the ban excludes the target from the fan-out the fold just computed.
        publishEvent(
            roomId,
            RoomEventPayload.MemberBan(targetAccountId, cause),
            mapOf("target" to targetAccountId),
        ) { node -> targetAccountId to node }

    override suspend fun publishMemberUnban(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        publishEvent(roomId, RoomEventPayload.MemberUnban(targetAccountId, cause), mapOf("target" to targetAccountId))

    override suspend fun publishSetAccess(
        roomId: RoomId,
        targetAccountId: AccountId,
        extraBits: Set<AccessBit>,
        cause: MessageId?,
    ): MessageId = publishEvent(
        roomId,
        RoomEventPayload.SetAccess(targetAccountId, AccessBits.of(extraBits), cause),
        mapOf("target" to targetAccountId),
    )

    override suspend fun publishSetting(roomId: RoomId, setting: SettingEntry, cause: MessageId?): MessageId =
        publishEvent(
            roomId,
            RoomEventPayload.SettingSet(setting.key, setting.value, cause),
            mapOf("key" to setting.key),
        )

    override suspend fun publishMemberJoin(
        roomId: RoomId,
        parents: List<MessageId>,
        candidates: Set<AccountId>,
    ): MessageId {
        val asked = candidates.take(MAX_WIRE_ID_LIST).toSet()
        val node = dagEngine.appendJoin(roomId, parents)
        // An orphan joiner has no genesis to fold yet: the commit is a no-op until the history arrives.
        foldAndCommit(roomId, "publish")
        broadcast(roomId, listOf(node), courtesies = asked.map { it to node })
        joinStream.emit(PublishedJoin(roomId, parents, asked))
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.MESSAGE_APPENDED,
            message = "Room MemberJoin published",
            fields = mapOf("roomId" to roomId, "candidates" to asked.size, "parents" to parents.size),
        )
        return node.messageId
    }

    override suspend fun publishSpaceMetadata(
        spaceId: SpaceId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ): MessageId {
        val id = publishEvent(spaceId.roomId, RoomEventPayload.SpaceMetadataSet(entries, media))
        mediaPush.pushHot(spaceId.roomId, media)
        return id
    }

    override suspend fun publishSpaceRoomLink(spaceId: SpaceId, roomId: RoomId, roomType: RoomType): MessageId =
        publishEvent(spaceId.roomId, RoomEventPayload.SpaceRoomLink(roomId, roomType), mapOf("linked" to roomId))

    override suspend fun publishSpaceRoomAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>,
    ): MessageId = publishEvent(
        spaceId.roomId,
        RoomEventPayload.SpaceRoomAccessSet(roomId, roleId, AccessBits.of(bits)),
        mapOf("linked" to roomId),
    )

    override suspend fun publishSpaceRoomSetting(spaceId: SpaceId, roomId: RoomId, setting: SettingEntry): MessageId =
        publishEvent(
            spaceId.roomId,
            RoomEventPayload.SpaceRoomSettingSet(roomId, setting.key, setting.value),
            mapOf("linked" to roomId, "key" to setting.key),
        )

    override suspend fun publishRoleCreated(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>): MessageId =
        publishEvent(spaceId.roomId, RoomEventPayload.RoleCreated(roleId, entries), mapOf("role" to roleId))

    override suspend fun publishRoleMetadata(
        spaceId: SpaceId,
        roleId: RoleId,
        entries: List<MetadataEntry>
    ): MessageId =
        publishEvent(spaceId.roomId, RoomEventPayload.RoleMetadataSet(roleId, entries), mapOf("role" to roleId))

    override suspend fun publishRoleAssign(spaceId: SpaceId, account: AccountId, roleId: RoleId): MessageId =
        publishEvent(
            spaceId.roomId,
            RoomEventPayload.RoleAssign(account, roleId),
            mapOf("role" to roleId, "target" to account),
        )

    override suspend fun publishRoleUnassign(spaceId: SpaceId, account: AccountId, roleId: RoleId): MessageId =
        publishEvent(
            spaceId.roomId,
            RoomEventPayload.RoleUnassign(account, roleId),
            mapOf("role" to roleId, "target" to account),
        )

    override suspend fun publishRoleDeleted(spaceId: SpaceId, roleId: RoleId): MessageId =
        publishEvent(spaceId.roomId, RoomEventPayload.RoleDeleted(roleId), mapOf("role" to roleId))

    override suspend fun publishSpaceRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ): MessageId {
        val id = publishEvent(
            spaceId.roomId,
            RoomEventPayload.SpaceRoomMetadataSet(roomId, entries, media),
            mapOf("linked" to roomId),
        )
        mediaPush.pushHot(spaceId.roomId, media)
        return id
    }

    override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp): MessageId =
        publishNode(roomId, MessageDraft.Pin(target, op), "Pin", mapOf("target" to target, "op" to op))

    override suspend fun publishRelation(roomId: RoomId, value: RelationValue): MessageId {
        ensureDerivedRoom(roomId)
        return publishEvent(roomId, RoomEventPayload.RelationSet(value), mapOf("value" to value))
    }

    override suspend fun publishAccountSettings(settings: List<AccountSetting>, initial: Boolean): MessageId {
        val room = derivedRooms.self()
        ensureGenesis(room)
        return publishEvent(
            room.roomId,
            RoomEventPayload.AccountSettingsSet(settings, initial),
            mapOf("initial" to initial),
        )
    }

    override suspend fun ensureDerivedRoom(roomId: RoomId) {
        val room = derivedRooms.find(roomId) ?: return
        if (localIdentity.getLocalAccountId() in room.members) ensureGenesis(room)
    }

    private suspend fun ensureGenesis(room: DerivedRoom) {
        val genesis = dagEngine.ensureDerivedGenesis(room) ?: return
        foldAndCommit(room.roomId, "publish")
        broadcast(room.roomId, listOf(genesis))
    }

    private suspend fun publishEvent(
        roomId: RoomId,
        event: RoomEventPayload,
        fields: Map<String, Any?> = emptyMap(),
        courtesy: (suspend (DagPayload) -> Pair<AccountId, DagPayload>?)? = null,
    ): MessageId =
        publishNode(roomId, MessageDraft.RoomEvent(event), event::class.simpleName.orEmpty(), fields, courtesy)

    /**
     * The one publish shape: engine append → synchronous fold + commit → broadcast (the fold first, so the
     * fan-out reads the fresh member set), plus the optional [courtesy] push to the one account that needs
     * the node although the fold excluded it. Returns the appended node's id.
     */
    private suspend fun publishNode(
        roomId: RoomId,
        draft: MessageDraft,
        label: String,
        fields: Map<String, Any?>,
        courtesy: (suspend (DagPayload) -> Pair<AccountId, DagPayload>?)? = null,
    ): MessageId {
        val node = dagEngine.append(roomId, draft)
        foldAndCommit(roomId, "publish")
        broadcast(roomId, listOf(node), courtesies = listOfNotNull(courtesy?.invoke(node)))
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.MESSAGE_APPENDED,
            message = "Room $label published",
            fields = mapOf("roomId" to roomId) + fields,
        )
        return node.messageId
    }

    /**
     * Common fan-out: [nodes] to every ACTIVE member (the just-committed fold
     * output — a newly added member is already in it), plus targeted
     * [courtesies] for the accounts that need a head start or would miss the
     * node. Unconditional and dedup-safe: a target that already holds a courtesy node no-ops it.
     */
    private suspend fun broadcast(
        roomId: RoomId,
        nodes: List<DagPayload>,
        courtesies: List<Pair<AccountId, DagPayload>> = emptyList(),
    ) {
        val members = roomRepository.membersOfRoom(roomId)
        coroutineScope {
            val sends = ArrayList<Deferred<*>>(nodes.size * members.size + courtesies.size)
            for (node in nodes) {
                for (member in members) {
                    sends.add(async { messageCarrier.sendMessage(member, node, audienceOf(node)) })
                }
            }
            for ((target, node) in courtesies) {
                sends.add(async { messageCarrier.sendMessage(target, node, audienceOf(node)) })
            }
            sends.awaitAll()
        }
        AppLog.debug(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.OUTBOX_MESSAGE_QUEUED,
            message = "Room events broadcast to room members",
            fields = mapOf("roomId" to roomId, "nodeCount" to nodes.size, "memberCount" to members.size),
        )
    }

    private suspend fun mutexFor(roomId: RoomId): Mutex = mapMutex.withLock {
        roomMutexes.getOrPut(roomId) { Mutex() }
    }

    /** Fold + commit; reads the filtered order only (the order doubles as the fold set). */
    private suspend fun foldAndCommit(roomId: RoomId, trigger: String) {
        mutexFor(roomId).withLock {
            val rows = messageRepository.findFoldableInRoom(roomId)
            if (rows.isEmpty()) return
            val byId = rows.associateBy { it.payload.messageId }
            val children = childAdjacency(byId)
            val order = canonicalOrder(byId, children)
            val ancestors = ancestorClosures(byId)
            // No genesis in store → skip commit (pre-genesis orphans fold once it lands).
            val genesis = resolveGenesis(order, byId) ?: return
            val nodes = HashMap<MessageId, RoomFoldNode>(byId.size)
            for ((id, row) in byId) nodes[id] = foldNodeOf(row)
            // The room type comes from the defining genesis; only a control room folds with a default role.
            val created = when (val event = nodes[genesis.nodeId]?.event) {
                is RoomEventPayload.RoomCreated -> RoomOrigin(event.roomName, event.roomType, event.spaceId)
                is RoomEventPayload.SelfRoomCreated -> RoomOrigin("", RoomType.SELF, null)
                else -> error("fold invariant violated: room $roomId without a defining genesis")
            }
            val defaultRoleId = if (created.type == RoomType.SPACE_CONTROL) {
                SpaceIds.defaultRoleId(cryptoProvider, SpaceId(roomId))
            } else {
                null
            }

            val current = roomFoldToFixpoint(
                order, nodes, ancestors, genesis, defaultRoleId,
                onOscillation = {
                    AppLog.warn(
                        component = LogComponent.ORCHESTRATOR,
                        event = LogEvent.ROOM_FOLD_OSCILLATED,
                        message = "Room fold restart loop oscillated; kept the maximal-seal fixpoint",
                        fields = mapOf("trigger" to trigger, "roomId" to roomId),
                    )
                },
            )
            commit(roomId, current, byId, created, trigger)
        }
    }

    /**
     * Storage→core adapter: decodes one row; null event = content message (rides the
     * order as a no-op) or undecodable bytes (unreachable for VERIFIED rows — the
     * engine REJECTs those at ingest — kept as the defensive backstop).
     */
    private fun foldNodeOf(row: StoredMessage): RoomFoldNode {
        val payload = row.payload
        val event = runCatching {
            (payload as? DagPayload.RoomEvent)?.decodeEvent()
        }.getOrNull()
        return RoomFoldNode(
            id = payload.messageId,
            // Trusted via §2: the engine binding-checks device↔account before VERIFIED.
            authorAccountId = payload.senderAccountId,
            createdAt = payload.createdAt,
            event = event,
            pin = payload is DagPayload.Pin,
        )
    }

    /**
     * Genesis: the unique `VERIFIED` empty-`prevIds` `RoomCreated` or `SelfRoomCreated` node. Self-certifying
     * `roomId`s admit exactly one per room (the engine REJECTs forged shapes), so this
     * is a lookup, not a competition — first in canonical order wins defensively. A DM or self room
     * may hold several (each device can mint one, docs/modules/friends/friends.md §3.3); they differ
     * in their author and id, which leave the members and the relation alike.
     */
    private fun resolveGenesis(order: List<MessageId>, byId: Map<MessageId, StoredMessage>): RoomGenesisInfo? {
        for (id in order) {
            val row = byId.getValue(id)
            if (row.payload.prevIds.isNotEmpty()) continue
            val event = runCatching {
                (row.payload as? DagPayload.RoomEvent)?.decodeEvent()
            }.getOrNull()
            if (event is RoomEventPayload.RoomCreated || event is RoomEventPayload.SelfRoomCreated) {
                return RoomGenesisInfo(id)
            }
        }
        return null
    }

    /**
     * The fold's verdict on every pin in the fold set (`VALID` iff in [validPins]), as verdict to ids, only for the
     * rows whose value changed. Pins outside the fold set stay unjudged (null) and do not count.
     */
    private fun changedPinVerdicts(
        rows: Map<MessageId, StoredMessage>,
        validPins: Set<MessageId>,
    ): Map<MessageAuthorization, List<MessageId>> = rows.values
        .filter { it.payload is DagPayload.Pin }
        .mapNotNull { row ->
            val id = row.payload.messageId
            val verdict = if (id in validPins) MessageAuthorization.VALID else MessageAuthorization.INVALID
            (id to verdict).takeIf { row.authorization != verdict }
        }
        .groupBy({ it.second }, { it.first })

    /**
     * The fold's output as storage: one [RoomFoldStore] transaction (the `rooms` row from the defining genesis
     * and the fold's settings, every member row, the access boundaries, for a control room its catalog and
     * metadata, and the pin verdicts). The core outputs decisions (ids, roles, bits), never display data.
     */
    private suspend fun commit(
        roomId: RoomId,
        result: RoomReplayResult,
        rows: Map<MessageId, StoredMessage>,
        created: RoomOrigin,
        trigger: String,
    ) {
        val output = result.output
        // Projection deferral (§5): the `room_members.account_id` FK stays — rows for
        // accounts not yet in `accounts` wait for a later fold. Devices imply the
        // account row, so deferred rows are unobservable in the interim.
        // TODO: [Finishing touches] bulk account-existence check once rooms outgrow the 20–40-user profile.
        val committed = output.members.filterKeys { accountId ->
            identityReader.getAccountIdentity(accountId) != null
        }
        for ((accountId, member) in committed) checkRemovalBoundary(roomId, accountId, member)
        val prev = mapMutex.withLock { lastCommits[roomId] }
        val pinVerdicts = changedPinVerdicts(rows, result.validPins)
        // Another account can send this device a self room of its own, whose settings are nobody's here.
        val accountSettings = output.accountSettings?.takeIf { roomId == derivedRooms.self().roomId }
        foldStore.commit(
            RoomFoldCommit(
                roomId = roomId,
                name = created.name,
                type = created.type,
                spaceId = created.spaceId,
                settings = output.settings,
                members = committed.values.map {
                    RoomMember(
                        it.accountId,
                        it.role,
                        it.status,
                        it.removalNodeId,
                        it.accessBits,
                        it.cause,
                        it.extraBits
                    )
                },
                boundaries = output.boundaries,
                relation = output.relation,
                accountSettings = accountSettings,
                space = output.space?.let { spaceCommit(roomId, it, prev?.space) },
                pinVerdicts = pinVerdicts,
            ),
        )
        val committedOutput = output.copy(members = committed)
        val changes = ArrayList<RoomStateChange>()
        if (prev == null) {
            // Baseline: silent except the room itself (the GUI filters UNKNOWN rooms until the genesis commit
            // lands). A space or a room claiming one that lands after boot also announces its state: the link
            // rule's inputs just changed.
            changes.add(RoomStateChange.RoomCommitted(roomId, created.name, created.type))
            if (trigger != BOOT_TRIGGER) {
                if (output.space != null) changes.add(RoomStateChange.SpaceChanged(SpaceId(roomId)))
                if (output.space != null || created.spaceId != null) changes.add(RoomStateChange.AccessChanged(roomId))
            }
        } else {
            changes.addAll(memberChanges(roomId, prev.members, committed))
            if (accessChanged(prev, committedOutput)) changes.add(RoomStateChange.AccessChanged(roomId))
            if (output.space != null && controlStateChanged(prev, committedOutput)) {
                changes.add(RoomStateChange.SpaceChanged(SpaceId(roomId)))
            }
            if (prev.relation != output.relation) changes.add(RoomStateChange.RelationChanged(roomId))
        }
        if (accountSettings != null && prev?.accountSettings != accountSettings) {
            changes.add(RoomStateChange.AccountSettingsChanged(roomId))
        }
        if (pinVerdicts.isNotEmpty()) changes.add(RoomStateChange.AuthorizationChanged(roomId))
        mapMutex.withLock { lastCommits[roomId] = committedOutput }
        for (change in changes) changeStream.emit(change)
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.ROOM_FOLD_COMMITTED,
            message = "Room fold committed",
            fields = mapOf(
                "trigger" to trigger,
                "roomId" to roomId,
                "members" to committed.size,
                "changes" to changes.size,
            ),
        )
    }

    /**
     * The `READ` boundary rides the member row: every honored removal has a defining node, an `ACTIVE` row has
     * none, and a banned or invited account has one only if it held `READ` before.
     */
    private fun checkRemovalBoundary(roomId: RoomId, accountId: AccountId, member: FoldRoomMember) {
        when (member.status) {
            RoomMemberStatus.REMOVED -> check(member.removalNodeId != null) {
                "fold invariant violated: removed member $accountId in room $roomId without a removal node"
            }

            RoomMemberStatus.ACTIVE -> check(member.removalNodeId == null) {
                "fold invariant violated: active member $accountId in room $roomId carries a removal node"
            }

            RoomMemberStatus.BANNED, RoomMemberStatus.INVITED -> Unit
        }
    }

    /**
     * A control room's derived state as a commit: the catalog, and the metadata of the space, of every room
     * the catalog lists and of every role, each replaced whole per subject and scoped to the control room. A room
     * that lost its metadata (also one the previous commit [prev] had) is replaced with nothing. A subject whose
     * metadata and media equal [prev]'s is left as stored.
     */
    private fun spaceCommit(roomId: RoomId, space: SpaceState, prev: SpaceState?): SpaceCommit {
        val spaceId = SpaceId(roomId)
        val rooms = LinkedHashSet<RoomId>()
        rooms.addAll(space.links.keys)
        rooms.addAll(space.roomMetadata.keys)
        rooms.addAll(space.roomMedia.keys)
        if (prev != null) {
            rooms.addAll(prev.roomMetadata.keys)
            rooms.addAll(prev.roomMedia.keys)
        }
        val roles = LinkedHashSet<RoleId>()
        roles.addAll(space.roleMetadata.keys)
        if (prev != null) roles.addAll(prev.roleMetadata.keys)
        val metadata = ArrayList<MetadataReplacement>()
        if (prev == null || prev.metadata != space.metadata || prev.media != space.media) {
            metadata.add(metadataReplacement(MetadataSubject.Space(spaceId), roomId, space.metadata, space.media))
        }
        for (role in roles) {
            val entries = space.roleMetadata[role].orEmpty()
            if (prev != null && prev.roleMetadata[role].orEmpty() == entries) continue
            metadata.add(metadataReplacement(MetadataSubject.Role(role), roomId, entries, emptyMap()))
        }
        for (linked in rooms) {
            val entries = space.roomMetadata[linked].orEmpty()
            val media = space.roomMedia[linked].orEmpty()
            if (prev != null && prev.roomMetadata[linked].orEmpty() == entries && prev.roomMedia[linked].orEmpty() == media) {
                continue
            }
            metadata.add(metadataReplacement(MetadataSubject.Room(linked), roomId, entries, media))
        }
        return SpaceCommit(
            spaceId,
            SpaceCatalog(
                space.links, space.access, space.roomArchived, space.formerOwners, space.roles, space.assignments,
            ),
            metadata,
        )
    }

    /**
     * One subject's committed metadata: the name always, the other entries under the network's text budget
     * (docs/modules/spaces/spaces.md A2), and every media ref.
     */
    private fun metadataReplacement(
        subject: MetadataSubject,
        scopeRoom: RoomId,
        entries: Map<String, String>,
        media: Map<String, MediaRef>,
    ): MetadataReplacement {
        val all = entries.map { (key, value) -> MetadataEntry(key, value) }
        val admitted = all.filter { it.key == MetadataBounds.NAME_KEY } +
                admittedFields(all, config.value.metadataBudgetBytes)
        return MetadataReplacement(
            subject,
            scopeRoom,
            admitted,
            media.map { (key, ref) -> StoredMediaRef(subject, scopeRoom, key, ref) },
        )
    }

    /**
     * The member changes between two commits: an account entering `ACTIVE` is added, one leaving it (to
     * `REMOVED`, `BANNED`, `INVITED` or no row) is removed, and an `ACTIVE` account's role may change. An
     * `INVITED` or `BANNED` row that was never `ACTIVE` emits nothing; a row that lands already `REMOVED`
     * (removed before its identity landed) emits the added-then-removed pair that keeps the ordering invariant.
     */
    private fun memberChanges(
        roomId: RoomId,
        prev: Map<AccountId, FoldRoomMember>,
        now: Map<AccountId, FoldRoomMember>,
    ): List<RoomStateChange> {
        val changes = ArrayList<RoomStateChange>()
        for ((accountId, member) in now) {
            val was = prev[accountId]
            val wasActive = was?.status == RoomMemberStatus.ACTIVE
            val isActive = member.status == RoomMemberStatus.ACTIVE
            if (!wasActive && isActive) {
                changes.add(RoomStateChange.MemberAdded(roomId, accountId, member.admission, was?.removalNodeId))
                if (member.role != RoomMemberRole.MEMBER) {
                    changes.add(RoomStateChange.MemberRoleChanged(roomId, accountId, member.role))
                }
            } else if (wasActive && !isActive) {
                changes.add(RoomStateChange.MemberRemoved(roomId, accountId))
            } else if (was != null && isActive && was.role != member.role) {
                changes.add(RoomStateChange.MemberRoleChanged(roomId, accountId, member.role))
            } else if (was == null && member.status == RoomMemberStatus.REMOVED) {
                changes.add(RoomStateChange.MemberAdded(roomId, accountId, null, null))
                changes.add(RoomStateChange.MemberRemoved(roomId, accountId))
            }
        }
        for ((accountId, was) in prev) {
            if (accountId !in now && was.status == RoomMemberStatus.ACTIVE) {
                changes.add(RoomStateChange.MemberRemoved(roomId, accountId))
            }
        }
        return changes
    }

    /** What decides a member's rendering and actions: effective and extra bits, and the `READ` boundary. */
    private data class MemberAccess(
        val accessBits: Set<AccessBit>,
        val extraBits: Set<AccessBit>,
        val removalNodeId: MessageId?,
    )

    /** Members that hold no bit and no boundary are left out: a row appearing without either changes no access. */
    private fun accessViewOf(output: RoomFoldOutput): Map<AccountId, MemberAccess> =
        output.members
            .mapValues { (_, member) -> MemberAccess(member.accessBits, member.extraBits, member.removalNodeId) }
            .filterValues { it != MemberAccess(emptySet(), emptySet(), null) }

    private fun accessChanged(prev: RoomFoldOutput, now: RoomFoldOutput): Boolean =
        accessViewOf(prev) != accessViewOf(now) || prev.boundaries != now.boundaries || prev.settings != now.settings

    private fun controlStateChanged(prev: RoomFoldOutput, now: RoomFoldOutput): Boolean =
        prev.space != now.space || prev.members != now.members || prev.settings != now.settings
}

/** The trigger of the boot sweep, whose first commits are silent (the consumers read the stored state at boot). */
private const val BOOT_TRIGGER = "boot"
