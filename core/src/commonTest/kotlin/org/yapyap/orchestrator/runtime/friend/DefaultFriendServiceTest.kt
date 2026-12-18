package org.yapyap.orchestrator.runtime.friend

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.DefaultDirectRooms
import org.yapyap.orchestrator.dag.RoomIds
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultFriendServiceTest {

    private val crypto = DefaultCryptoProvider()
    private val local = AccountId("local")
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val stranger = AccountId("stranger")
    private val cooldown = 30.days
    private val now = epochSeconds(10_000_000L)

    private val clock = FakeClock(now)
    private val identities = InMemoryIdentityStore()
    private val resolver = FakeIdentityResolver(local, PeerId("local-device"))
    private val rooms = FakeRoomRepository()
    private val directRooms = DefaultDirectRooms(identities, resolver, crypto)
    private val config = MutableStateFlow(OrchestratorConfig(friendRequestCooldown = cooldown))
    private val roomChanges = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 8)
    private val identityChanges = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 8)
    private val published = mutableListOf<Pair<RoomId, RelationValue>>()
    private var publishFailure: DagException? = null

    private val roomEvents = object : NoopRoomEventProjector() {
        override val stateChanges: Flow<RoomStateChange> = roomChanges
        override suspend fun publishRelation(roomId: RoomId, value: RelationValue): MessageId {
            publishFailure?.let { throw it }
            published += roomId to value
            return MessageId(Uuid.random())
        }
    }
    private val globalEvents = NoopGlobalEventProjector(identityChanges)
    private val service = DefaultFriendService(
        rooms, roomEvents, globalEvents, directRooms, identities, resolver, config, clock,
    )

    init {
        listOf(local, alice, bob).forEach { addAccount(it) }
    }

    private fun addAccount(account: AccountId, status: IdentityStatus = IdentityStatus.ACTIVE) {
        identities.accounts[account.id] = AccountIdentity(account, account.id)
        identities.identityStatuses[account.id] = status
    }

    private suspend fun roomOf(account: AccountId): RoomId = RoomIds.directRoomId(crypto, local, account)

    /** Stores the DM with [account] as the fold would commit it, with [relation] and the local account's block. */
    private suspend fun seedDm(
        account: AccountId,
        relation: PairRelation = PairRelation.NONE,
        blocked: Boolean = false,
    ) {
        val roomId = roomOf(account)
        rooms.ensureRoomExists(roomId, RoomType.DIRECT, "")
        rooms.upsertMember(roomId, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        rooms.upsertMember(
            roomId, account, RoomMemberRole.MEMBER,
            if (blocked) RoomMemberStatus.REMOVED else RoomMemberStatus.ACTIVE,
        )
        rooms.relations[roomId] = relation
    }

    private fun requested(by: AccountId, at: Instant, rejectedAt: Instant? = null) =
        PairRelation(RelationState.REQUESTED, by, at, rejectedAt, null)

    private fun rejected(requester: AccountId, at: Instant) =
        PairRelation(RelationState.REJECTED, requester, null, at, null)

    private val friends = PairRelation(RelationState.FRIENDS, null, null, null, null)

    private fun TestScope.startService() {
        service.start(backgroundScope)
        runCurrent()
    }

    private suspend fun assertPublished(account: AccountId, value: RelationValue) =
        assertEquals(listOf(roomOf(account) to value), published)

    private fun assertRefused(refusal: FriendRefusal, outcome: Outcome<FriendRefusal>) {
        assertEquals(Outcome.Refused(refusal), outcome)
        assertEquals(emptyList(), published)
    }

    // relations

    @Test
    fun relations_noDms_isEmpty() = runTest {
        startService()

        assertEquals(Relations.EMPTY, service.relations.value)
    }

    @Test
    fun relations_friendsDm_listsFriend() = runTest {
        seedDm(alice, friends)

        startService()

        assertEquals(setOf(alice), service.relations.value.friends)
    }

    @Test
    fun relations_requestToLocal_isIncomingWithRequestTime() = runTest {
        val at = now - 5.days
        seedDm(alice, requested(alice, at))

        startService()

        assertEquals(mapOf(alice to at), service.relations.value.incoming)
        assertEquals(emptySet(), service.relations.value.outgoing)
    }

    @Test
    fun relations_requestFromLocal_isOutgoing() = runTest {
        seedDm(alice, requested(local, now))

        startService()

        assertEquals(setOf(alice), service.relations.value.outgoing)
        assertEquals(emptyMap(), service.relations.value.incoming)
    }

    @Test
    fun relations_declinedRequestOfLocal_isRejectedWithRequestAgainAtAfterCooldown() = runTest {
        val at = now - 2.days
        seedDm(alice, rejected(local, at))

        startService()

        assertEquals(mapOf(alice to at + cooldown), service.relations.value.rejected)
    }

    @Test
    fun relations_declinedRequestOfTheOther_isListedNowhere() = runTest {
        seedDm(alice, rejected(alice, now - 2.days))

        startService()

        assertEquals(Relations.EMPTY, service.relations.value)
    }

    @Test
    fun relations_blockedAccount_isBlocked() = runTest {
        seedDm(alice, blocked = true)

        startService()

        assertEquals(setOf(alice), service.relations.value.blocked)
    }

    @Test
    fun relations_blockedAccountsPendingRequest_isNotIncoming() = runTest {
        seedDm(alice, requested(alice, now - 1.days), blocked = true)

        startService()

        assertEquals(emptyMap(), service.relations.value.incoming)
        assertEquals(setOf(alice), service.relations.value.blocked)
    }

    @Test
    fun relations_requestWithinCooldownAfterLocalDecline_isNotIncoming() = runTest {
        val declinedAt = now - 10.days
        seedDm(alice, requested(alice, declinedAt + cooldown - 1.seconds, rejectedAt = declinedAt))

        startService()

        assertEquals(emptyMap(), service.relations.value.incoming)
    }

    @Test
    fun relations_requestAfterCooldownFollowingLocalDecline_isIncoming() = runTest {
        val declinedAt = now - 40.days
        val at = declinedAt + cooldown
        seedDm(alice, requested(alice, at, rejectedAt = declinedAt))

        startService()

        assertEquals(mapOf(alice to at), service.relations.value.incoming)
    }

    @Test
    fun relations_bannedAccount_isOmitted() = runTest {
        seedDm(alice, friends)
        seedDm(bob, friends)
        addAccount(alice, IdentityStatus.BANNED)

        startService()

        assertEquals(setOf(bob), service.relations.value.friends)
    }

    @Test
    fun relations_unknownAccount_isOmitted() = runTest {
        seedDm(stranger, friends)

        startService()

        assertEquals(Relations.EMPTY, service.relations.value)
    }

    @Test
    fun start_relationChangedEmitted_refreshesRelations() = runTest {
        startService()
        seedDm(alice, friends)

        roomChanges.emit(RoomStateChange.RelationChanged(roomOf(alice)))
        runCurrent()

        assertEquals(setOf(alice), service.relations.value.friends)
    }

    @Test
    fun start_accountRemovedEmitted_refreshesRelations() = runTest {
        seedDm(alice, friends)
        startService()
        addAccount(alice, IdentityStatus.BANNED)

        identityChanges.emit(IdentityStateChange.AccountRemoved(alice))
        runCurrent()

        assertEquals(emptySet(), service.relations.value.friends)
    }

    // request

    @Test
    fun request_noStoredDm_publishesFriendIntoThePairsRoom() = runTest {
        assertEquals(Outcome.Published, service.request(alice))

        assertPublished(alice, RelationValue.FRIEND)
    }

    @Test
    fun request_incomingRequest_acceptsWithFriend() = runTest {
        seedDm(alice, requested(alice, now - 1.days))

        assertEquals(Outcome.Published, service.request(alice))

        assertPublished(alice, RelationValue.FRIEND)
    }

    @Test
    fun request_rejectedAndCooldownPassed_publishesFriend() = runTest {
        seedDm(alice, rejected(local, now - cooldown))

        assertEquals(Outcome.Published, service.request(alice))

        assertPublished(alice, RelationValue.FRIEND)
    }

    @Test
    fun request_rejectedWithinCooldown_refusesCooldown() = runTest {
        seedDm(alice, rejected(local, now - cooldown + 1.seconds))

        assertRefused(FriendRefusal.COOLDOWN, service.request(alice))
    }

    @Test
    fun request_alreadyFriends_refusesNotApplicable() = runTest {
        seedDm(alice, friends)

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.request(alice))
    }

    @Test
    fun request_ownRequestPending_refusesNotApplicable() = runTest {
        seedDm(alice, requested(local, now))

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.request(alice))
    }

    @Test
    fun request_blockedAccount_refusesNotApplicable() = runTest {
        seedDm(alice, blocked = true)

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.request(alice))
    }

    @Test
    fun request_localAccount_refusesLocalAccount() = runTest {
        assertRefused(FriendRefusal.LOCAL_ACCOUNT, service.request(local))
    }

    @Test
    fun request_unknownAccount_refusesUnknownAccount() = runTest {
        assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, service.request(stranger))
    }

    @Test
    fun request_bannedAccount_refusesRemovedAccount() = runTest {
        addAccount(alice, IdentityStatus.BANNED)

        assertRefused(FriendRefusal.REMOVED_ACCOUNT, service.request(alice))
    }

    @Test
    fun request_dagRefusesWrite_refusesNotReady() = runTest {
        publishFailure = DagException.LocalDeviceUnconfirmed()

        assertRefused(FriendRefusal.NOT_READY, service.request(alice))
    }

    // withdraw

    @Test
    fun withdraw_ownRequestPending_publishesNone() = runTest {
        seedDm(alice, requested(local, now))

        assertEquals(Outcome.Published, service.withdraw(alice))

        assertPublished(alice, RelationValue.NONE)
    }

    @Test
    fun withdraw_noRequest_refusesNotApplicable() = runTest {
        seedDm(alice)

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.withdraw(alice))
    }

    @Test
    fun withdraw_requestIsTheOthers_refusesNotApplicable() = runTest {
        seedDm(alice, requested(alice, now))

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.withdraw(alice))
    }

    @Test
    fun withdraw_noStoredDm_refusesNotApplicable() = runTest {
        assertRefused(FriendRefusal.NOT_APPLICABLE, service.withdraw(alice))
    }

    @Test
    fun withdraw_localAccount_refusesLocalAccount() = runTest {
        assertRefused(FriendRefusal.LOCAL_ACCOUNT, service.withdraw(local))
    }

    @Test
    fun withdraw_unknownAccount_refusesUnknownAccount() = runTest {
        assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, service.withdraw(stranger))
    }

    @Test
    fun withdraw_bannedAccount_refusesRemovedAccount() = runTest {
        seedDm(alice, requested(local, now))
        addAccount(alice, IdentityStatus.BANNED)

        assertRefused(FriendRefusal.REMOVED_ACCOUNT, service.withdraw(alice))
    }

    @Test
    fun withdraw_dagRefusesWrite_refusesNotReady() = runTest {
        seedDm(alice, requested(local, now))
        publishFailure = DagException.LocalDeviceUnconfirmed()

        assertRefused(FriendRefusal.NOT_READY, service.withdraw(alice))
    }

    // decline

    @Test
    fun decline_incomingRequest_publishesDeclined() = runTest {
        seedDm(alice, requested(alice, now))

        assertEquals(Outcome.Published, service.decline(alice))

        assertPublished(alice, RelationValue.DECLINED)
    }

    @Test
    fun decline_ownRequestPending_refusesNotApplicable() = runTest {
        seedDm(alice, requested(local, now))

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.decline(alice))
    }

    @Test
    fun decline_noRequest_refusesNotApplicable() = runTest {
        seedDm(alice, friends)

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.decline(alice))
    }

    @Test
    fun decline_localAccount_refusesLocalAccount() = runTest {
        assertRefused(FriendRefusal.LOCAL_ACCOUNT, service.decline(local))
    }

    @Test
    fun decline_unknownAccount_refusesUnknownAccount() = runTest {
        assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, service.decline(stranger))
    }

    @Test
    fun decline_bannedAccount_refusesRemovedAccount() = runTest {
        addAccount(alice, IdentityStatus.BANNED)

        assertRefused(FriendRefusal.REMOVED_ACCOUNT, service.decline(alice))
    }

    @Test
    fun decline_dagRefusesWrite_refusesNotReady() = runTest {
        seedDm(alice, requested(alice, now))
        publishFailure = DagException.LocalDeviceUnconfirmed()

        assertRefused(FriendRefusal.NOT_READY, service.decline(alice))
    }

    // removeFriend

    @Test
    fun removeFriend_friends_publishesNone() = runTest {
        seedDm(alice, friends)

        assertEquals(Outcome.Published, service.removeFriend(alice))

        assertPublished(alice, RelationValue.NONE)
    }

    @Test
    fun removeFriend_notFriends_refusesNotApplicable() = runTest {
        seedDm(alice, requested(local, now))

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.removeFriend(alice))
    }

    @Test
    fun removeFriend_localAccount_refusesLocalAccount() = runTest {
        assertRefused(FriendRefusal.LOCAL_ACCOUNT, service.removeFriend(local))
    }

    @Test
    fun removeFriend_unknownAccount_refusesUnknownAccount() = runTest {
        assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, service.removeFriend(stranger))
    }

    @Test
    fun removeFriend_bannedAccount_refusesRemovedAccount() = runTest {
        seedDm(alice, friends)
        addAccount(alice, IdentityStatus.BANNED)

        assertRefused(FriendRefusal.REMOVED_ACCOUNT, service.removeFriend(alice))
    }

    @Test
    fun removeFriend_dagRefusesWrite_refusesNotReady() = runTest {
        seedDm(alice, friends)
        publishFailure = DagException.LocalDeviceUnconfirmed()

        assertRefused(FriendRefusal.NOT_READY, service.removeFriend(alice))
    }

    // block

    @Test
    fun block_friends_publishesBlocked() = runTest {
        seedDm(alice, friends)

        assertEquals(Outcome.Published, service.block(alice))

        assertPublished(alice, RelationValue.BLOCKED)
    }

    @Test
    fun block_noStoredDm_publishesBlocked() = runTest {
        assertEquals(Outcome.Published, service.block(alice))

        assertPublished(alice, RelationValue.BLOCKED)
    }

    @Test
    fun block_alreadyBlocked_refusesNotApplicable() = runTest {
        seedDm(alice, blocked = true)

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.block(alice))
    }

    @Test
    fun block_localAccount_refusesLocalAccount() = runTest {
        assertRefused(FriendRefusal.LOCAL_ACCOUNT, service.block(local))
    }

    @Test
    fun block_unknownAccount_refusesUnknownAccount() = runTest {
        assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, service.block(stranger))
    }

    @Test
    fun block_bannedAccount_refusesRemovedAccount() = runTest {
        addAccount(alice, IdentityStatus.BANNED)

        assertRefused(FriendRefusal.REMOVED_ACCOUNT, service.block(alice))
    }

    @Test
    fun block_dagRefusesWrite_refusesNotReady() = runTest {
        publishFailure = DagException.LocalDeviceUnconfirmed()

        assertRefused(FriendRefusal.NOT_READY, service.block(alice))
    }

    // unblock

    @Test
    fun unblock_blocked_publishesNone() = runTest {
        seedDm(alice, blocked = true)

        assertEquals(Outcome.Published, service.unblock(alice))

        assertPublished(alice, RelationValue.NONE)
    }

    @Test
    fun unblock_notBlocked_refusesNotApplicable() = runTest {
        seedDm(alice, friends)

        assertRefused(FriendRefusal.NOT_APPLICABLE, service.unblock(alice))
    }

    @Test
    fun unblock_localAccount_refusesLocalAccount() = runTest {
        assertRefused(FriendRefusal.LOCAL_ACCOUNT, service.unblock(local))
    }

    @Test
    fun unblock_unknownAccount_refusesUnknownAccount() = runTest {
        assertRefused(FriendRefusal.UNKNOWN_ACCOUNT, service.unblock(stranger))
    }

    @Test
    fun unblock_bannedAccount_refusesRemovedAccount() = runTest {
        seedDm(alice, blocked = true)
        addAccount(alice, IdentityStatus.BANNED)

        assertRefused(FriendRefusal.REMOVED_ACCOUNT, service.unblock(alice))
    }

    @Test
    fun unblock_dagRefusesWrite_refusesNotReady() = runTest {
        seedDm(alice, blocked = true)
        publishFailure = DagException.LocalDeviceUnconfirmed()

        assertRefused(FriendRefusal.NOT_READY, service.unblock(alice))
    }
}

/** A [GlobalEventProjector] whose only live part is the change flow; every publish is unused here. */
private class NoopGlobalEventProjector(
    override val stateChanges: Flow<IdentityStateChange>,
) : GlobalEventProjector {
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) = error(UNUSED)

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) =
        error(UNUSED)

    override suspend fun publishOwnAccountDevice(invite: Invite) = error(UNUSED)
    override suspend fun publishRelayedDevice(request: RecoveryRequest) = error(UNUSED)
    override suspend fun publishGrantAdmin(targetAccountId: AccountId) = error(UNUSED)
    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) = error(UNUSED)
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) =
        error(UNUSED)

    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) = error(UNUSED)
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = error(UNUSED)
    override suspend fun publishUpdateAccountMetadata(
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ) = error(UNUSED)

    override suspend fun seedProvisionalMember(accountId: AccountId) = error(UNUSED)
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = error(UNUSED)

    private companion object {
        const val UNUSED = "not used"
    }
}
