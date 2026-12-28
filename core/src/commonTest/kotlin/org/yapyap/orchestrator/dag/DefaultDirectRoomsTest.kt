package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeLocalConfirmation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class DefaultDirectRoomsTest {
    private val crypto = DefaultCryptoProvider()
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")

    private val accountIds = LinkedHashSet<AccountId>()
    private val reader = object : IdentityReader by FakeLocalConfirmation() {
        override suspend fun getAllAccountIds(): Set<AccountId> = accountIds.toSet()
    }
    private val directRooms = DefaultDirectRooms(reader, FakeIdentities(localDeviceId = PeerId("alice-device"), localAccountId = alice), crypto)

    private suspend fun accountsOf(roomId: RoomId): Set<AccountId>? =
        directRooms.pairOf(roomId)?.let { setOf(it.first, it.second) }

    @Test
    fun pairOf_everyPairOfKnownAccounts_isFound() = runTest {
        accountIds += listOf(alice, bob, carol)

        for ((a, b) in listOf(alice to bob, alice to carol, bob to carol)) {
            assertEquals(setOf(a, b), accountsOf(RoomIds.directRoomId(crypto, a, b)))
        }
    }

    @Test
    fun pairOf_ordinaryRoomId_isNull() = runTest {
        accountIds += listOf(alice, bob)

        assertNull(directRooms.pairOf(RoomId(Uuid.random())))
    }

    @Test
    fun pairOf_accountAddedAfterAnEarlierLookup_isFound() = runTest {
        accountIds += listOf(alice, bob)
        directRooms.pairOf(RoomId(Uuid.random()))

        accountIds += carol

        assertEquals(setOf(alice, carol), accountsOf(RoomIds.directRoomId(crypto, alice, carol)))
        assertEquals(setOf(alice, bob), accountsOf(RoomIds.directRoomId(crypto, alice, bob)))
    }

    @Test
    fun pairOf_accountRowGone_dropsItsPairs() = runTest {
        accountIds += listOf(alice, bob, carol)
        directRooms.pairOf(RoomId(Uuid.random()))

        accountIds -= carol

        assertNull(directRooms.pairOf(RoomIds.directRoomId(crypto, alice, carol)))
    }

    @Test
    fun pairOf_unknownAccount_isNull() = runTest {
        accountIds += listOf(alice, bob)

        assertNull(directRooms.pairOf(RoomIds.directRoomId(crypto, alice, carol)))
    }

    @Test
    fun membersOf_directAndSelfRooms_areTheAccountsOfTheirIds() = runTest {
        accountIds += listOf(alice, bob)

        assertEquals(setOf(alice), directRooms.membersOf(directRooms.selfRoom()))
        assertEquals(setOf(bob), directRooms.membersOf(RoomIds.selfRoomId(crypto, bob)))
        assertEquals(setOf(alice, bob), directRooms.membersOf(RoomIds.directRoomId(crypto, alice, bob)))
        assertNull(directRooms.membersOf(RoomIds.selfRoomId(crypto, carol)))
    }

    @Test
    fun roomWith_otherAccount_isThePairsRoom() = runTest {
        assertEquals(RoomIds.directRoomId(crypto, alice, bob), directRooms.roomWith(bob))
    }

    @Test
    fun roomWith_localAccount_isNull() = runTest {
        assertNull(directRooms.roomWith(alice))
    }
}
