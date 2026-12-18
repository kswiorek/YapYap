package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DirectRoomIdTest {
    private val crypto = DefaultCryptoProvider()
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")

    @Test
    fun directRoomId_eitherOrder_isTheSame() = runTest {
        assertEquals(RoomIds.directRoomId(crypto, alice, bob), RoomIds.directRoomId(crypto, bob, alice))
    }

    @Test
    fun directRoomId_differentPairs_differ() = runTest {
        assertNotEquals(
            RoomIds.directRoomId(crypto, alice, bob),
            RoomIds.directRoomId(crypto, alice, AccountId("carol")),
        )
    }

    @Test
    fun directRoomId_oneAccount_fails() = runTest {
        assertFailsWith<IllegalArgumentException> { RoomIds.directRoomId(crypto, alice, alice) }
    }

    @Test
    fun directRoomId_genesisOfTheSamePair_derivesAnotherId() = runTest {
        val genesis = RoomIds.createGenesis(
            crypto = crypto,
            genesisMessageId = MessageId(Uuid.random()),
            senderAccountId = alice,
            authorDeviceId = PeerId("alice-device"),
            createdAt = Instant.fromEpochSeconds(1_000),
            event = RoomEventPayload.RoomCreated(listOf(alice, bob), "", RoomType.DIRECT, null),
        )

        assertNotEquals(RoomIds.directRoomId(crypto, alice, bob), genesis.roomId)
    }
}
