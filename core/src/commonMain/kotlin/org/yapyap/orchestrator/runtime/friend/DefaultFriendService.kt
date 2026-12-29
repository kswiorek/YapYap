package org.yapyap.orchestrator.runtime.friend

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.DerivedRoom
import org.yapyap.orchestrator.dag.DerivedRooms
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.store.DirectRelationWrite
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.time.Instant

/**
 * [FriendService] over the DMs' committed relations and their `RelationSet` writes: [relations] is refreshed on every
 * room and identity change; each action pre-checks the pair's stored standing and publishes through the room
 * projector, which mints the DM first when needed. The decline times come from the writes themselves (§4.4): the fold
 * keeps none.
 */
internal class DefaultFriendService(
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val roomEvents: RoomEventProjector,
    private val globalEvents: GlobalEventProjector,
    private val pipeline: InboundMessagePipeline,
    private val dagEngine: DagEngine,
    private val derivedRooms: DerivedRooms,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
) : FriendService {

    private val _relations = MutableStateFlow(Relations.EMPTY)
    override val relations: StateFlow<Relations> = _relations.asStateFlow()

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            refresh()
            launch { roomEvents.stateChanges.collect { refresh() } }
            launch { globalEvents.stateChanges.collect { refresh() } }
            // A relation write that changes no state (a dismissal: none at none) still changes the decline times,
            // so the writes themselves refresh too: those ingested, those appended here, and those verified later.
            launch {
                pipeline.ingestResults.collect {
                    if (it.verificationState == VerificationState.VERIFIED && isRelationSet(it.payload)) refresh()
                }
            }
            launch { dagEngine.appended.collect { if (isRelationSet(it)) refresh() } }
            launch {
                dagEngine.verificationStateChanges.collect {
                    if (it.toState == VerificationState.VERIFIED && derivedRooms.find(it.roomId) is DerivedRoom.Direct) refresh()
                }
            }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    private suspend fun refresh() {
        val local = localIdentity.getLocalAccountId()
        val active = identityReader.getAllAccounts().filter { it.status == IdentityStatus.ACTIVE }.map { it.accountId }
            .toSet()
        val writes = messageRepository.relationWrites(local).groupBy { it.roomId }
        val friends = mutableSetOf<AccountId>()
        val incoming = mutableMapOf<AccountId, Instant>()
        val outgoing = mutableSetOf<AccountId>()
        val rejected = mutableMapOf<AccountId, Instant>()
        val declined = mutableMapOf<AccountId, Instant>()
        val blocked = mutableSetOf<AccountId>()
        for (standing in roomRepository.directStandings(local)) {
            val other = standing.other
            if (other !in active) continue
            val roomWrites = writes[standing.roomId].orEmpty()
            lastDecline(roomWrites, local)?.let { declined[other] = it }
            if (standing.blocked) {
                blocked += other
                continue
            }
            val relation = standing.relation
            when (relation.state) {
                RelationState.NONE -> rejection(roomWrites, local, other)?.let { rejected[other] = it }
                RelationState.FRIENDS -> friends += other
                RelationState.REQUESTED -> if (relation.requester == local) {
                    outgoing += other
                } else {
                    incoming[other] = checkNotNull(relation.requestedAt)
                }
            }
        }
        _relations.value = Relations(friends, incoming, outgoing, rejected, declined, blocked)
    }

    private fun isRelationSet(payload: DagPayload): Boolean =
        payload is DagPayload.RoomEvent && runCatching { payload.decodeEvent() }.getOrNull() is RoomEventPayload.RelationSet

    /** When [author] last declined a request in the DM, if ever. */
    private fun lastDecline(writes: List<DirectRelationWrite>, author: AccountId): Instant? =
        writes.filter { it.author == author && it.value == RelationValue.DECLINED }.maxOfOrNull { it.at }

    /**
     * When [other] declined [local]'s request, if that decline is newer than everything [local] wrote in the DM since:
     * a new request or a dismissal (a none) by [local] ends it.
     */
    private fun rejection(writes: List<DirectRelationWrite>, local: AccountId, other: AccountId): Instant? {
        val declinedAt = lastDecline(writes, other) ?: return null
        val ownLast = writes.filter { it.author == local }.maxOfOrNull { it.at }
        return declinedAt.takeIf { ownLast == null || it > ownLast }
    }

    override suspend fun request(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.FRIEND) { standing, local ->
            val relation = standing.relation
            when {
                standing.blocked -> FriendRefusal.NOT_APPLICABLE
                relation.state == RelationState.FRIENDS -> FriendRefusal.NOT_APPLICABLE
                relation.state == RelationState.REQUESTED && relation.requester == local -> FriendRefusal.NOT_APPLICABLE
                else -> null
            }
        }

    override suspend fun withdraw(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.NONE) { standing, local ->
            pendingFrom(standing, local)?.takeIf {
                standing.blocked || standing.relation.state != RelationState.NONE ||
                        rejection(messageRepository.relationWrites(local, standing.roomId), local, account) == null
            }
        }

    override suspend fun decline(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.DECLINED) { standing, _ -> pendingFrom(standing, account) }

    override suspend fun removeFriend(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.NONE) { standing, _ ->
            FriendRefusal.NOT_APPLICABLE.takeIf { standing.relation.state != RelationState.FRIENDS }
        }

    override suspend fun block(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.BLOCKED) { standing, _ -> FriendRefusal.NOT_APPLICABLE.takeIf { standing.blocked } }

    override suspend fun unblock(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.NONE) { standing, _ -> FriendRefusal.NOT_APPLICABLE.takeIf { !standing.blocked } }

    /** [FriendRefusal.NOT_APPLICABLE] unless a request by [requester] is pending. */
    private fun pendingFrom(standing: DirectStanding, requester: AccountId): FriendRefusal? =
        FriendRefusal.NOT_APPLICABLE.takeUnless {
            standing.relation.state == RelationState.REQUESTED && standing.relation.requester == requester
        }

    /**
     * Writes [value] into the local account's DM with [account] unless the account or [refusal] of the pair's
     * standing (a DM with nothing stored stands at no relation, unblocked) refuses it.
     */
    private suspend fun act(
        account: AccountId,
        value: RelationValue,
        refusal: suspend (DirectStanding, AccountId) -> FriendRefusal?,
    ): Outcome<FriendRefusal> {
        val local = localIdentity.getLocalAccountId()
        val roomId = derivedRooms.directWith(account)?.roomId ?: return Outcome.Refused(FriendRefusal.LOCAL_ACCOUNT)
        when (identityReader.getAccountStatus(account)) {
            null -> return Outcome.Refused(FriendRefusal.UNKNOWN_ACCOUNT)
            IdentityStatus.BANNED -> return Outcome.Refused(FriendRefusal.REMOVED_ACCOUNT)
            IdentityStatus.ACTIVE -> Unit
        }
        val standing = roomRepository.directStandings(local).firstOrNull { it.roomId == roomId }
            ?: DirectStanding(roomId, account, blocked = false, relation = PairRelation.NONE)
        refusal(standing, local)?.let { return Outcome.Refused(it) }
        return try {
            roomEvents.publishRelation(roomId, value)
            Outcome.Published
        } catch (e: DagException) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Relation not written while syncing",
                fields = mapOf("roomId" to roomId, "reason" to e.message),
            )
            Outcome.Refused(FriendRefusal.NOT_READY)
        }
    }
}
