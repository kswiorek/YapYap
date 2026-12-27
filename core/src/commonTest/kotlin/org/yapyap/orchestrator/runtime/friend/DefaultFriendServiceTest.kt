package org.yapyap.orchestrator.runtime.friend

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.DefaultDirectRooms
import org.yapyap.orchestrator.dag.RoomIds
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.RoomWrite
import org.yapyap.testfixtures.RoomWriteKind
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultFriendServiceTest {

    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val stranger = AccountId("stranger")
    private val now = epochSeconds(10_000_000L)

    private val world = ServiceWorld()
    private val local = world.localAccount
    private val directRooms = DefaultDirectRooms(world.stores.identity, world.identities, world.crypto)

    /** Adds standings the store cannot hold (a member without an account row) to the stored ones. */
    private val extraStandings = mutableListOf<DirectStanding>()
    private val rooms = object : RoomRepository by world.stores.rooms {
        override suspend fun directStandings(local: AccountId): List<DirectStanding> =
            world.stores.rooms.directStandings(local) + extraStandings
    }
    private val service = DefaultFriendService(
        rooms, world.stores.messages, world.roomEvents, world.globalEvents, world.pipeline, world.dagEngine,
        directRooms, world.stores.identity, world.identities,
    )

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun seedAccounts(vararg accounts: AccountId = arrayOf(alice, bob)) {
        world.account(local)
        accounts.forEach { world.account(it) }
    }

    private suspend fun ban(account: AccountId) = world.account(account, status = IdentityStatus.BANNED)

    private suspend fun roomOf(account: AccountId): RoomId = RoomIds.directRoomId(world.crypto, local, account)

    /** Stores the DM with [account] as the fold would commit it, with [relation] and the local account's block. */
    private suspend fun seedDm(
        account: AccountId,
        relation: PairRelation = PairRelation.NONE,
        blocked: Boolean = false,
    ) {
        val other = if (blocked) RoomMemberStatus.REMOVED else RoomMemberStatus.ACTIVE
        world.commitRoom(
            roomOf(account),
            RoomType.DIRECT,
            listOf(
                RoomMember(local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
                RoomMember(account, RoomMemberRole.MEMBER, other),
            ),
            name = "",
            relation = relation,
        )
    }

    private fun requested(by: AccountId, at: Instant) =
        PairRelation(RelationState.REQUESTED, by, at, null)

    private val friends = PairRelation(RelationState.FRIENDS, null, null, null)

    /** Stores a relation write of [author] in the DM with [account], which must be committed. */
    private suspend fun write(account: AccountId, author: AccountId, value: RelationValue, at: Instant) =
        world.event(roomOf(account), author, RoomEventPayload.RelationSet(value), at = at)

    private fun TestScope.startService() {
        service.start(backgroundScope)
        runCurrent()
    }

    private suspend fun assertPublished(account: AccountId, value: RelationValue) =
        assertEquals(
            listOf(RoomWrite(RoomWriteKind.RELATION, roomOf(account), detail = value)),
            world.roomEvents.writes,
        )

    // relations

    @Test
    fun relations_noDms_isEmpty() = runTest {
        seedAccounts()
        startService()

        assertEquals(Relations.EMPTY, service.relations.value)
    }

    @Test
    fun relations_friendsDm_listsFriend() = runTest {
        seedAccounts()
        seedDm(alice, friends)

        startService()

        assertEquals(setOf(alice), service.relations.value.friends)
    }

    @Test
    fun relations_requestToLocal_isIncomingWithRequestTime() = runTest {
        seedAccounts()
        val at = now - 5.days
        seedDm(alice, requested(alice, at))

        startService()

        assertEquals(mapOf(alice to at), service.relations.value.incoming)
        assertEquals(emptySet(), service.relations.value.outgoing)
    }

    @Test
    fun relations_requestFromLocal_isOutgoing() = runTest {
        seedAccounts()
        seedDm(alice, requested(local, now))

        startService()

        assertEquals(setOf(alice), service.relations.value.outgoing)
        assertEquals(emptyMap(), service.relations.value.incoming)
    }

    @Test
    fun relations_otherDeclinedLocalsRequest_isRejectedWithDeclineTime() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, local, RelationValue.FRIEND, now - 5.days)
        write(alice, alice, RelationValue.DECLINED, now - 2.days)

        startService()

        assertEquals(mapOf(alice to now - 2.days), service.relations.value.rejected)
        assertEquals(emptyMap(), service.relations.value.declined)
    }

    @Test
    fun relations_localRequestedAgainAfterDecline_endsRejection() = runTest {
        seedAccounts()
        seedDm(alice, requested(local, now))
        write(alice, alice, RelationValue.DECLINED, now - 2.days)
        write(alice, local, RelationValue.FRIEND, now - 1.days)

        startService()

        assertEquals(emptyMap(), service.relations.value.rejected)
        assertEquals(setOf(alice), service.relations.value.outgoing)
    }

    @Test
    fun relations_localWithdrewAfterDecline_endsRejection() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, alice, RelationValue.DECLINED, now - 2.days)
        write(alice, local, RelationValue.NONE, now - 1.days)

        startService()

        assertEquals(emptyMap(), service.relations.value.rejected)
    }

    @Test
    fun relations_dismissalAppendedAfterStart_endsRejection() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, alice, RelationValue.DECLINED, now - 2.days)
        startService()
        assertEquals(setOf(alice), service.relations.value.rejected.keys)

        // A none at none changes no room state: the appended write itself must refresh the relations.
        world.dagEngine.emitAppended(write(alice, local, RelationValue.NONE, now - 1.days))
        runCurrent()

        assertEquals(emptyMap(), service.relations.value.rejected)
    }

    @Test
    fun relations_localDeclinedOthersRequest_isInDeclinedNotRejected() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, alice, RelationValue.FRIEND, now - 5.days)
        write(alice, local, RelationValue.DECLINED, now - 3.days)

        startService()

        assertEquals(mapOf(alice to now - 3.days), service.relations.value.declined)
        assertEquals(emptyMap(), service.relations.value.rejected)
    }

    @Test
    fun relations_localDeclinedTwice_declinedHoldsTheLastTime() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, local, RelationValue.DECLINED, now - 9.days)
        write(alice, local, RelationValue.DECLINED, now - 3.days)

        startService()

        assertEquals(mapOf(alice to now - 3.days), service.relations.value.declined)
    }

    @Test
    fun relations_requestAfterLocalDecline_isStillIncoming() = runTest {
        seedAccounts()
        val at = now - 1.days
        seedDm(alice, requested(alice, at))
        write(alice, local, RelationValue.DECLINED, now - 10.days)
        write(alice, alice, RelationValue.FRIEND, at)

        startService()

        assertEquals(mapOf(alice to at), service.relations.value.incoming)
        assertEquals(mapOf(alice to now - 10.days), service.relations.value.declined)
    }

    @Test
    fun relations_blockedAfterDecline_keepsDeclinedAndNoRejection() = runTest {
        seedAccounts()
        seedDm(alice, blocked = true)
        write(alice, local, RelationValue.DECLINED, now - 3.days)
        write(alice, alice, RelationValue.DECLINED, now - 1.days)

        startService()

        assertEquals(mapOf(alice to now - 3.days), service.relations.value.declined)
        assertEquals(emptyMap(), service.relations.value.rejected)
    }

    @Test
    fun relations_otherDeclinedWhileFriends_isNotRejected() = runTest {
        seedAccounts()
        seedDm(alice, friends)
        write(alice, alice, RelationValue.DECLINED, now - 1.days)

        startService()

        assertEquals(emptyMap(), service.relations.value.rejected)
    }

    @Test
    fun relations_blockedAccount_isBlocked() = runTest {
        seedAccounts()
        seedDm(alice, blocked = true)

        startService()

        assertEquals(setOf(alice), service.relations.value.blocked)
    }

    @Test
    fun relations_blockedAccountsPendingRequest_isNotIncoming() = runTest {
        seedAccounts()
        seedDm(alice, requested(alice, now - 1.days), blocked = true)

        startService()

        assertEquals(emptyMap(), service.relations.value.incoming)
        assertEquals(setOf(alice), service.relations.value.blocked)
    }

    @Test
    fun relations_bannedAccount_isOmitted() = runTest {
        seedAccounts()
        seedDm(alice, friends)
        seedDm(bob, friends)
        ban(alice)

        startService()

        assertEquals(setOf(bob), service.relations.value.friends)
    }

    @Test
    fun relations_unknownAccount_isOmitted() = runTest {
        seedAccounts()
        extraStandings += DirectStanding(roomOf(stranger), stranger, blocked = false, friends)

        startService()

        assertEquals(Relations.EMPTY, service.relations.value)
    }

    @Test
    fun start_relationChangedEmitted_refreshesRelations() = runTest {
        seedAccounts()
        startService()
        seedDm(alice, friends)

        world.roomEvents.changes.emit(RoomStateChange.RelationChanged(roomOf(alice)))
        runCurrent()

        assertEquals(setOf(alice), service.relations.value.friends)
    }

    @Test
    fun start_accountRemovedEmitted_refreshesRelations() = runTest {
        seedAccounts()
        seedDm(alice, friends)
        startService()
        ban(alice)

        world.globalEvents.emit(IdentityStateChange.AccountRemoved(alice))
        runCurrent()

        assertEquals(emptySet(), service.relations.value.friends)
    }

    // refusals

    /** An action on an account, with the state of the pair's DM under which the account may do it. */
    private class Action(
        val name: String,
        val relation: PairRelation? = null,
        val blocked: Boolean = false,
        val run: suspend (AccountId) -> Outcome<FriendRefusal>,
    )

    private val actions = listOf(
        Action("request") { service.request(it) },
        Action("withdraw", relation = requested(AccountId("local-account"), now)) { service.withdraw(it) },
        Action("decline", relation = requested(AccountId("friend-2"), now)) { service.decline(it) },
        Action("removeFriend", relation = friends) { service.removeFriend(it) },
        Action("block") { service.block(it) },
        Action("unblock", blocked = true) { service.unblock(it) },
    )

    /** One account per action, `friend-0` onwards, each with the DM its action applies to. */
    private suspend fun seedApplicable(): List<Pair<Action, AccountId>> {
        val targets = actions.mapIndexed { index, action -> action to AccountId("friend-$index") }
        seedAccounts(*targets.map { it.second }.toTypedArray())
        for ((action, target) in targets) {
            if (action.relation != null || action.blocked) {
                seedDm(target, action.relation ?: PairRelation.NONE, action.blocked)
            }
        }
        return targets
    }

    private fun assertRefused(refusal: FriendRefusal, outcome: Outcome<FriendRefusal>, case: String) {
        assertEquals(Outcome.Refused(refusal), outcome, case)
        assertEquals(emptyList(), world.roomEvents.writes, case)
    }

    @Test
    fun actions_localAccount_refuseLocalAccount() = runTest {
        seedAccounts()

        for (action in actions) assertRefused(FriendRefusal.LOCAL_ACCOUNT, action.run(local), action.name)
    }

    @Test
    fun actions_unknownAccount_refuseUnknownAccount() = runTest {
        seedAccounts()

        for (action in actions) assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, action.run(stranger), action.name)
    }

    @Test
    fun actions_bannedAccount_refuseRemovedAccount() = runTest {
        val targets = seedApplicable()
        targets.forEach { ban(it.second) }

        for ((action, target) in targets) {
            assertRefused(FriendRefusal.REMOVED_ACCOUNT, action.run(target), action.name)
        }
    }

    @Test
    fun actions_dagRefusesWrite_refuseNotReady() = runTest {
        val targets = seedApplicable()
        world.roomEvents.onPublish = { throw DagException.LocalDeviceUnconfirmed() }

        for ((action, target) in targets) {
            assertRefused(FriendRefusal.NOT_READY, action.run(target), action.name)
        }
    }

    @Test
    fun actions_notApplicableToTheRelation_refuseNotApplicable() = runTest {
        class Case(
            val name: String,
            val action: suspend (AccountId) -> Outcome<FriendRefusal>,
            val seed: suspend (AccountId) -> Unit,
        )

        val cases = listOf(
            Case("request, already friends", service::request) { seedDm(it, friends) },
            Case("request, own request pending", service::request) { seedDm(it, requested(local, now)) },
            Case("request, blocked", service::request) { seedDm(it, blocked = true) },
            Case("withdraw, rejection ended by a later write", service::withdraw) {
                seedDm(it)
                write(it, it, RelationValue.DECLINED, now - 2.days)
                write(it, local, RelationValue.NONE, now - 1.days)
            },
            Case("withdraw, rejection of a blocked account", service::withdraw) {
                seedDm(it, blocked = true)
                write(it, it, RelationValue.DECLINED, now - 1.days)
            },
            Case("withdraw, no request", service::withdraw) { seedDm(it) },
            Case("withdraw, the request is the other's", service::withdraw) { seedDm(it, requested(it, now)) },
            Case("withdraw, no stored DM", service::withdraw) {},
            Case("decline, own request pending", service::decline) { seedDm(it, requested(local, now)) },
            Case("decline, no request", service::decline) { seedDm(it, friends) },
            Case("removeFriend, not friends", service::removeFriend) { seedDm(it, requested(local, now)) },
            Case("block, already blocked", service::block) { seedDm(it, blocked = true) },
            Case("unblock, not blocked", service::unblock) { seedDm(it, friends) },
        )
        val targets = cases.indices.map { AccountId("friend-$it") }
        seedAccounts(*targets.toTypedArray())

        for ((case, target) in cases.zip(targets)) {
            case.seed(target)
            assertRefused(FriendRefusal.NOT_APPLICABLE, case.action(target), case.name)
        }
    }

    // publishes

    @Test
    fun request_noStoredDm_publishesFriendIntoThePairsRoom() = runTest {
        seedAccounts()
        assertEquals(Outcome.Published, service.request(alice))

        assertPublished(alice, RelationValue.FRIEND)
    }

    @Test
    fun request_incomingRequest_acceptsWithFriend() = runTest {
        seedAccounts()
        seedDm(alice, requested(alice, now - 1.days))

        assertEquals(Outcome.Published, service.request(alice))

        assertPublished(alice, RelationValue.FRIEND)
    }

    @Test
    fun request_afterOthersDecline_publishesFriend() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, local, RelationValue.FRIEND, now - 5.days)
        write(alice, alice, RelationValue.DECLINED, now - 1.days)

        assertEquals(Outcome.Published, service.request(alice))

        assertPublished(alice, RelationValue.FRIEND)
    }

    @Test
    fun withdraw_ownRequestPending_publishesNone() = runTest {
        seedAccounts()
        seedDm(alice, requested(local, now))

        assertEquals(Outcome.Published, service.withdraw(alice))

        assertPublished(alice, RelationValue.NONE)
    }

    @Test
    fun withdraw_standingRejection_publishesNone() = runTest {
        seedAccounts()
        seedDm(alice)
        write(alice, local, RelationValue.FRIEND, now - 5.days)
        write(alice, alice, RelationValue.DECLINED, now - 1.days)

        assertEquals(Outcome.Published, service.withdraw(alice))

        assertPublished(alice, RelationValue.NONE)
    }

    @Test
    fun decline_incomingRequest_publishesDeclined() = runTest {
        seedAccounts()
        seedDm(alice, requested(alice, now))

        assertEquals(Outcome.Published, service.decline(alice))

        assertPublished(alice, RelationValue.DECLINED)
    }

    @Test
    fun removeFriend_friends_publishesNone() = runTest {
        seedAccounts()
        seedDm(alice, friends)

        assertEquals(Outcome.Published, service.removeFriend(alice))

        assertPublished(alice, RelationValue.NONE)
    }

    @Test
    fun block_friends_publishesBlocked() = runTest {
        seedAccounts()
        seedDm(alice, friends)

        assertEquals(Outcome.Published, service.block(alice))

        assertPublished(alice, RelationValue.BLOCKED)
    }

    @Test
    fun block_noStoredDm_publishesBlocked() = runTest {
        seedAccounts()
        assertEquals(Outcome.Published, service.block(alice))

        assertPublished(alice, RelationValue.BLOCKED)
    }

    @Test
    fun unblock_blocked_publishesNone() = runTest {
        seedAccounts()
        seedDm(alice, blocked = true)

        assertEquals(Outcome.Published, service.unblock(alice))

        assertPublished(alice, RelationValue.NONE)
    }
}
