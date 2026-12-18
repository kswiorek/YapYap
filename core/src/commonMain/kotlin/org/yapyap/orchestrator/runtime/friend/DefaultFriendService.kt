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
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.DirectRooms
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.envelopes.RelationValue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * [FriendService] over the DMs' committed relations: [relations] is read in one statement and refreshed on every
 * room and identity change; each action pre-checks the pair's stored standing and publishes through the room
 * projector, which mints the DM first when needed.
 */
internal class DefaultFriendService(
    private val roomRepository: RoomRepository,
    private val roomEvents: RoomEventProjector,
    private val globalEvents: GlobalEventProjector,
    private val directRooms: DirectRooms,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
    private val clock: Clock,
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
        val cooldown = config.value.friendRequestCooldown
        val friends = mutableSetOf<AccountId>()
        val incoming = mutableMapOf<AccountId, Instant>()
        val outgoing = mutableSetOf<AccountId>()
        val rejected = mutableMapOf<AccountId, Instant>()
        val blocked = mutableSetOf<AccountId>()
        for (standing in roomRepository.directStandings(local)) {
            val other = standing.other
            if (other !in active) continue
            if (standing.blocked) {
                blocked += other
                continue
            }
            val relation = standing.relation
            when (relation.state) {
                RelationState.NONE -> Unit
                RelationState.FRIENDS -> friends += other
                RelationState.REQUESTED -> if (relation.requester == local) {
                    outgoing += other
                } else if (!withinCooldown(standing, cooldown)) {
                    incoming[other] = checkNotNull(relation.requestedAt)
                }

                RelationState.REJECTED -> if (relation.requester == local) {
                    rejected[other] = checkNotNull(relation.rejectedAt) + cooldown
                }
            }
        }
        _relations.value = Relations(friends, incoming, outgoing, rejected, blocked)
    }

    /** A request sent within [cooldown] of the decline of the same account's previous one is ignored (§4.4). */
    private fun withinCooldown(standing: DirectStanding, cooldown: Duration): Boolean {
        val rejectedAt = standing.relation.rejectedAt ?: return false
        return checkNotNull(standing.relation.requestedAt) < rejectedAt + cooldown
    }

    override suspend fun request(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.FRIEND) { standing, local ->
            val relation = standing.relation
            when {
                standing.blocked -> FriendRefusal.NOT_APPLICABLE
                relation.state == RelationState.FRIENDS -> FriendRefusal.NOT_APPLICABLE
                relation.state == RelationState.REQUESTED && relation.requester == local -> FriendRefusal.NOT_APPLICABLE
                relation.state == RelationState.REJECTED && relation.requester == local &&
                        clock.now() < checkNotNull(relation.rejectedAt) + config.value.friendRequestCooldown ->
                    FriendRefusal.COOLDOWN

                else -> null
            }
        }

    override suspend fun withdraw(account: AccountId): Outcome<FriendRefusal> =
        act(account, RelationValue.NONE) { standing, local -> pendingFrom(standing, local) }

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
        refusal: (DirectStanding, AccountId) -> FriendRefusal?,
    ): Outcome<FriendRefusal> {
        val local = localIdentity.getLocalAccountId()
        val roomId = directRooms.roomWith(account) ?: return Outcome.Refused(FriendRefusal.LOCAL_ACCOUNT)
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
