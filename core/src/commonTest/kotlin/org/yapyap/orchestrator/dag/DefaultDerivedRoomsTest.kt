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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class DefaultDerivedRoomsTest {
    private val crypto = DefaultCryptoProvider()
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")

    private val accountIds = LinkedHashSet<AccountId>()
    private val reader = object : IdentityReader by FakeLocalConfirmation() {
        override suspend fun getAllAccountIds(): Set<AccountId> = accountIds.toSet()
    }
    private val derivedRooms = DefaultDerivedRooms(reader, FakeIdentities(localDeviceId = PeerId("alice-device"), localAccountId = alice), crypto)

    private suspend fun membersOf(roomId: RoomId): Set<AccountId>? = derivedRooms.find(roomId)?.members

    @Test
    fun find_everyPairOfKnownAccounts_isTheirDirectRoom() = runTest {
        accountIds += listOf(alice, bob, carol)

        for ((a, b) in listOf(alice to bob, alice to carol, bob to carol)) {
            val id = RoomIds.directRoomId(crypto, a, b)
            val room = assertIs<DerivedRoom.Direct>(derivedRooms.find(id))
            assertEquals(id, room.roomId)
            assertEquals(setOf(a, b), room.members)
        }
    }

    @Test
    fun find_knownAccountsSelfRoom_isTheirs() = runTest {
        accountIds += listOf(alice, bob)

        for (account in listOf(alice, bob)) {
            val room = assertIs<DerivedRoom.Self>(derivedRooms.find(RoomIds.selfRoomId(crypto, account)))
            assertEquals(setOf(account), room.members)
        }
    }

    @Test
    fun find_ordinaryRoomId_isNull() = runTest {
        accountIds += listOf(alice, bob)

        assertNull(derivedRooms.find(RoomId(Uuid.random())))
    }

    @Test
    fun find_accountAddedAfterAnEarlierLookup_findsItsRooms() = runTest {
        accountIds += listOf(alice, bob)
        derivedRooms.find(RoomId(Uuid.random()))

        accountIds += carol

        assertEquals(setOf(alice, carol), membersOf(RoomIds.directRoomId(crypto, alice, carol)))
        assertEquals(setOf(alice, bob), membersOf(RoomIds.directRoomId(crypto, alice, bob)))
        assertEquals(setOf(carol), membersOf(RoomIds.selfRoomId(crypto, carol)))
    }

    @Test
    fun find_accountRowGone_dropsItsRooms() = runTest {
        accountIds += listOf(alice, bob, carol)
        derivedRooms.find(RoomId(Uuid.random()))

        accountIds -= carol

        assertNull(derivedRooms.find(RoomIds.directRoomId(crypto, alice, carol)))
        assertNull(derivedRooms.find(RoomIds.selfRoomId(crypto, carol)))
    }

    @Test
    fun find_unknownAccount_isNull() = runTest {
        accountIds += listOf(alice, bob)

        assertNull(derivedRooms.find(RoomIds.directRoomId(crypto, alice, carol)))
        assertNull(derivedRooms.find(RoomIds.selfRoomId(crypto, carol)))
    }

    @Test
    fun find_ownSelfRoomWhileTheLocalAccountIsUnknown_isFound() = runTest {
        assertEquals(derivedRooms.self(), derivedRooms.find(RoomIds.selfRoomId(crypto, alice)))
    }

    @Test
    fun directWith_otherAccount_isThePairsRoom() = runTest {
        assertEquals(RoomIds.directRoomId(crypto, alice, bob), derivedRooms.directWith(bob)?.roomId)
    }

    @Test
    fun directWith_localAccount_isNull() = runTest {
        assertNull(derivedRooms.directWith(alice))
    }
}
