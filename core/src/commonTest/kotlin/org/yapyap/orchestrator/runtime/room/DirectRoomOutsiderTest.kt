package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.RoomIds
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.uuid.Uuid

/**
 * A changed client that writes in a DM of two others (docs/modules/friends/friends.md §3.5) while this device can't tell
 * yet whose room it is, since it doesn't know the other account of the pair.
 */
class DirectRoomOutsiderTest {
    private val device = RoomDevice("phone")
    private val world = device.world
    private val local = world.localAccount
    private val friend = AccountId("friend")
    private val outsider = AccountId("outsider")

    @AfterTest
    fun close() = world.close()

    private suspend fun dm(): RoomId = RoomIds.directRoomId(world.crypto, local, friend)

    private fun text(room: RoomId, author: AccountId, parent: MessageId, at: Long) = DagPayload.Text(
        MessageId(Uuid.random()), room, author, PeerId("${author.id}-device"), listOf(parent), epochSeconds(at),
        "from ${author.id}", authorSignature = SIGNATURE,
    )

    private fun genesis(room: RoomId, author: AccountId, members: List<AccountId>) = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = author,
        authorDeviceId = PeerId("${author.id}-device"),
        prevIds = emptyList(),
        createdAt = epochSeconds(1),
        eventBytes = RoomEventPayload.RoomCreated(members, "", RoomType.DIRECT, null).encode(),
        authorSignature = SIGNATURE,
    )

    private suspend fun TestScope.meet(account: AccountId) {
        world.account(account)
        world.device(account, PeerId("${account.id}-device"))
        device.projector.stop()
        device.projector.start(backgroundScope)
        runCurrent()
    }

    @Test
    fun outsidersMessage_beforeThePairsOtherAccountIsKnown_neverAppears() = runTest {
        device.boot(this)
        meet(outsider)
        val room = dm()
        val start = genesis(room, friend, listOf(local, friend))
        val early = text(room, outsider, start.messageId, at = 2)
        device.engine.ingest(early)
        device.engine.ingest(start)
        assertEquals(emptyList(), shown(room))

        meet(friend)
        val friends = text(room, friend, start.messageId, at = 3)
        device.engine.ingest(friends)
        val late = device.engine.ingest(text(room, outsider, friends.messageId, at = 4))

        assertEquals(listOf(friends.messageId), shown(room))
        assertFalse(world.stores.messages.isRenderable(room, early.messageId))
        assertEquals(setOf(local, friend), assertNotNull(device.rooms.room(room)).members.map { it.accountId }.toSet())
        assertEquals(VerificationState.REJECTED, late?.verificationState)
    }

    @Test
    fun outsidersGenesis_beforeThePairsOtherAccountIsKnown_givesThemNoRoom() = runTest {
        device.boot(this)
        meet(outsider)
        val room = dm()

        for (members in listOf(listOf(local, outsider), listOf(local, friend), listOf(local, friend, outsider))) {
            val forged = device.engine.ingest(genesis(room, outsider, members))
            assertEquals(VerificationState.REJECTED, forged?.verificationState, "$members")
        }
        meet(friend)

        assertEquals(emptyList(), shown(room))
        assertFalse(world.stores.messages.hasVerifiedGenesis(room))
    }

    private suspend fun shown(room: RoomId): List<MessageId> =
        world.stores.messages.renderableMessagesInRoom(room, limit = 10).map { it.payload.messageId }

    private companion object {
        val SIGNATURE = byteArrayOf(1, 2, 3)
    }
}
