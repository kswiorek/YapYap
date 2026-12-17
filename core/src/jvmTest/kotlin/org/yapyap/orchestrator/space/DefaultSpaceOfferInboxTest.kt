package org.yapyap.orchestrator.space

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.DefaultSpaceRepository
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.routing.message.port.SpaceOfferVerdict
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private class OfferTestLocalIdentity(private val account: AccountId) : LocalIdentity {
    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = error("not used")
    override suspend fun getLocalAccountIdentity(): AccountIdentity = error("not used")
    override suspend fun getLocalDeviceId(): PeerId = PeerId("device-of-${account.id}")
    override suspend fun getLocalAccountId(): AccountId = account
}

class DefaultSpaceOfferInboxTest {
    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val space = SpaceId(RoomId(Uuid.random()))
    private val room = RoomId(Uuid.random())
    private val control = MessageId(Uuid.random())
    private val clock = FakeClock(epochSeconds(1_000))
    private val localAccount = AccountId("local")

    private fun offer(hint: String? = "Club", spaceId: SpaceId = space) = SpaceOfferPayload.Offer(
        spaceId = spaceId,
        controlParents = listOf(control),
        roomParents = listOf(SpaceOfferPayload.RoomParents(room, listOf(control))),
        candidates = listOf(AccountId("alice")),
        nameHint = hint,
    )

    private inner class Fixture(
        val inbox: DefaultSpaceOfferInbox,
        val repository: DefaultSpaceRepository,
        val rooms: DefaultRoomRepository,
        val identity: DefaultIdentityStore,
    ) {
        suspend fun account(id: String, status: IdentityStatus = IdentityStatus.ACTIVE): AccountId {
            val account = AccountId(id)
            identity.upsertChainAccount(account, null, AccountRole.MEMBER, status, id)
            return account
        }
    }

    private fun fixture(config: OrchestratorConfig = OrchestratorConfig()): Fixture {
        val db: YapYapDatabase = openMemoryDatabase().also { connection = it }.database
        val identity = DefaultIdentityStore(db, DeviceType.DESKTOP)
        val repository = DefaultSpaceRepository(db)
        val rooms = DefaultRoomRepository(db)
        val inbox = DefaultSpaceOfferInbox(
            spaceRepository = repository,
            roomRepository = rooms,
            identity = identity,
            localIdentity = OfferTestLocalIdentity(localAccount),
            config = MutableStateFlow(config),
            clock = clock,
        )
        return Fixture(inbox, repository, rooms, identity)
    }

    @Test
    fun receive_activeSender_storesOfferAndPublishesIt() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }
        val alice = f.account("alice")

        f.inbox.receive(offer(), alice)

        val expected = StoredSpaceOffer(
            spaceId = space,
            inviter = alice,
            controlParents = listOf(control),
            roomParents = mapOf(room to listOf(control)),
            candidates = listOf(AccountId("alice")),
            nameHint = "Club",
            receivedAt = clock.now(),
        )
        assertEquals(listOf(expected), f.repository.offers())
        assertEquals(listOf(expected), f.inbox.offers.value)
    }

    @Test
    fun receive_sameInviterAndSpace_replacesTheEarlierOffer() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }
        val alice = f.account("alice")
        f.inbox.receive(offer("Old"), alice)
        clock.advanceTo(epochSeconds(2_000))

        f.inbox.receive(offer("New"), alice)

        val stored = f.inbox.offers.value.single()
        assertEquals("New", stored.nameHint)
        assertEquals(epochSeconds(2_000), stored.receivedAt)
    }

    @Test
    fun receive_twoInviters_keepsBothOffers() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }
        f.inbox.receive(offer(), f.account("alice"))
        f.inbox.receive(offer(), f.account("bob"))

        assertEquals(setOf(AccountId("alice"), AccountId("bob")), f.inbox.offers.value.map { it.inviter }.toSet())
    }

    @Test
    fun receive_bannedSender_isIgnored() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }

        f.inbox.receive(offer(), f.account("mallory", IdentityStatus.BANNED))

        assertTrue(f.repository.offers().isEmpty())
        assertTrue(f.inbox.offers.value.isEmpty())
    }

    @Test
    fun receive_globalSpaceId_isIgnored() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }

        val verdict = f.inbox.receive(offer(spaceId = SpaceId(RoomId.GLOBAL)), f.account("alice"))

        assertEquals(SpaceOfferVerdict.Processed, verdict)
        assertTrue(f.repository.offers().isEmpty())
        assertTrue(f.inbox.offers.value.isEmpty())
    }

    @Test
    fun receive_unknownSender_isIgnored() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }

        f.inbox.receive(offer(), AccountId("stranger"))

        assertTrue(f.repository.offers().isEmpty())
    }

    @Test
    fun dismiss_removesTheOfferAndPublishes() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }
        val alice = f.account("alice")
        f.inbox.receive(offer(), alice)

        f.inbox.dismiss(space, alice)

        assertNull(f.repository.offer(space, alice))
        assertTrue(f.inbox.offers.value.isEmpty())
    }

    private fun stored(spaceId: SpaceId, inviter: AccountId, at: Long) = StoredSpaceOffer(
        spaceId = spaceId,
        inviter = inviter,
        controlParents = listOf(control),
        roomParents = emptyMap(),
        candidates = emptyList(),
        nameHint = null,
        receivedAt = epochSeconds(at),
    )

    @Test
    fun start_dropsOffersOlderThanTheLifetimeAndKeepsFreshOnes() = runTest {
        val f = fixture()
        val alice = f.account("alice")
        val bob = f.account("bob")
        clock.advanceTo(clock.now() + OrchestratorConfig().spaceOfferLifetime + 1.hours)
        f.repository.upsertOffer(stored(space, alice, at = 1_000))
        f.repository.upsertOffer(stored(space, bob, at = clock.now().epochSeconds))

        f.inbox.start(backgroundScope)

        // Expiry runs on the database dispatcher, so wait for the published result rather than the test scheduler.
        f.inbox.offers.first { offers -> offers.map { it.inviter } == listOf(bob) }
        assertEquals(listOf(bob), f.inbox.offers.value.map { it.inviter })
        assertEquals(listOf(bob), f.repository.offers().map { it.inviter })
        f.inbox.stop()
    }

    @Test
    fun receive_inboxNotStarted_answersNotReadyAndStoresNothing() = runTest {
        val f = fixture()
        val alice = f.account("alice")

        assertEquals(SpaceOfferVerdict.NotReady, f.inbox.receive(offer(), alice))

        assertTrue(f.repository.offers().isEmpty())
    }

    @Test
    fun receive_storedOffer_answersProcessed() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }

        assertEquals(SpaceOfferVerdict.Processed, f.inbox.receive(offer(), f.account("alice")))
    }

    @Test
    fun receive_spaceAlreadyJoined_isIgnoredButProcessed() = runTest {
        val f = fixture().also { it.inbox.start(backgroundScope) }
        val alice = f.account("alice")
        f.account(localAccount.id)
        f.rooms.ensureRoomExists(space.roomId, RoomType.SPACE_CONTROL, "space")
        f.rooms.upsertMember(space.roomId, localAccount, RoomMemberRole.MEMBER)

        val verdict = f.inbox.receive(offer(), alice)

        assertEquals(SpaceOfferVerdict.Processed, verdict)
        assertTrue(f.repository.offers().isEmpty())
    }

    @Test
    fun receive_moreOffersThanPerInviterCap_keepsTheNewestOfThatInviter() = runTest {
        val f = fixture(OrchestratorConfig(maxSpaceOffersPerInviter = 2, maxSpaceOffersTotal = 4)).also {
            it.inbox.start(backgroundScope)
        }
        val alice = f.account("alice")
        val spaces = List(3) { SpaceId(RoomId(Uuid.random())) }
        for (spaceId in spaces) {
            f.inbox.receive(offer(spaceId = spaceId), alice)
            clock.advanceTo(clock.now() + 1.minutes)
        }

        assertEquals(spaces.drop(1).toSet(), f.repository.offers().map { it.spaceId }.toSet())
    }

    @Test
    fun receive_moreOffersThanTotalCap_evictsTheOldest() = runTest {
        val f = fixture(OrchestratorConfig(maxSpaceOffersPerInviter = 2, maxSpaceOffersTotal = 4)).also {
            it.inbox.start(backgroundScope)
        }
        val spaces = List(5) { SpaceId(RoomId(Uuid.random())) }
        // Five inviters stay under the per-inviter cap of 2 while the total passes 4.
        val inviters = List(5) { f.account("inviter$it") }
        spaces.forEachIndexed { index, spaceId ->
            f.inbox.receive(offer(spaceId = spaceId), inviters[index % inviters.size])
            clock.advanceTo(clock.now() + 1.minutes)
        }

        assertEquals(spaces.drop(1).toSet(), f.repository.offers().map { it.spaceId }.toSet())
    }
}
