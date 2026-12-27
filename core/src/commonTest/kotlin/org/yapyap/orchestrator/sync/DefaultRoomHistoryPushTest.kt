package org.yapyap.orchestrator.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.room.MemberAdmission
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.RecordingMessageCarrier
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class ClosureCountingMessages(private val inner: MessageRepository) : MessageRepository by inner {
    var closureQueries = 0

    override suspend fun findAncestorClosure(messageId: MessageId, excluding: MessageId?): List<StoredMessage> {
        closureQueries++
        return inner.findAncestorClosure(messageId, excluding)
    }
}

private val PushOwner = AccountId("owner")
private val PushAdmin = AccountId("admin")
private val PushJoiner = AccountId("joiner")

/** A room with an owner, an admin and a just-added member, and the push as [local]'s device runs it. */
private class PushHarness(local: AccountId, pushMax: Int, roomType: RoomType) : AutoCloseable {
    private val world = ChatWorld()
    val room = world.addRoom(roomType)
    val changes = MutableSharedFlow<RoomStateChange>()
    val messages = ClosureCountingMessages(world.messages)
    val carrier = RecordingMessageCarrier()
    val push = DefaultRoomHistoryPush(
        roomChanges = changes,
        roomRepository = world.rooms,
        messageRepository = messages,
        messageCarrier = carrier,
        localIdentity = FakeIdentities(localAccountId = local),
        config = MutableStateFlow(OrchestratorConfig(historyPushMax = pushMax)),
    )
    private var second = 0L

    suspend fun seed(joinerStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE) {
        world.join(PushOwner, room, role = RoomMemberRole.OWNER)
        world.join(PushAdmin, room, role = RoomMemberRole.ADMIN)
        world.join(PushJoiner, room, status = joinerStatus)
    }

    override fun close() = world.close()

    /** What was pushed, to whom. */
    fun sent(): List<Pair<AccountId, MessageId>> = carrier.sent.map { it.target to it.payload.messageId }

    suspend fun genesis(): MessageId = node(
        PushOwner,
        RoomEventPayload.RoomCreated(listOf(PushOwner, PushAdmin), "Club", RoomType.TEXT_CHANNEL, null),
        emptyList(),
    )

    suspend fun event(author: AccountId, event: RoomEventPayload, parent: MessageId): MessageId =
        node(author, event, listOf(parent))

    suspend fun text(parent: MessageId): MessageId =
        world.store(world.text(PushOwner, listOf(parent), room, at = tick())).messageId

    suspend fun reaction(target: MessageId, parent: MessageId): MessageId =
        world.store(world.reaction(target, PushAdmin, listOf(parent), at = tick()).copy(roomId = room)).messageId

    private suspend fun node(author: AccountId, event: RoomEventPayload, parents: List<MessageId>): MessageId =
        world.store(world.roomEvent(author, parents, room, event.encode(), at = tick())).messageId

    private fun tick() = ++second

    /** The change the fold emits when [admittedAt] (authorised by [authorisers]) made the joiner `ACTIVE`. */
    fun added(admittedAt: MessageId, vararg authorisers: AccountId, removal: MessageId? = null) =
        RoomStateChange.MemberAdded(room, PushJoiner, MemberAdmission(admittedAt, authorisers.toSet()), removal)

    fun pushedToJoiner(ids: List<MessageId>) = ids.map { PushJoiner to it }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultRoomHistoryPushTest {
    private val harnesses = mutableListOf<PushHarness>()

    private suspend fun harness(
        local: AccountId,
        pushMax: Int = 500,
        roomType: RoomType = RoomType.TEXT_CHANNEL,
        joinerStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    ) = PushHarness(local, pushMax, roomType).also { harnesses += it; it.seed(joinerStatus) }

    @AfterTest
    fun closeDb() = harnesses.forEach { it.close() }

    @Test
    fun memberAdded_localIsTheAdderInAChatRoom_pushesTheClosureOfTheAddOldestFirst() =
        runTest(UnconfinedTestDispatcher()) {
            val h = harness(local = PushAdmin)
            val genesis = h.genesis()
            val first = h.text(genesis)
            val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), first)
            h.text(add)
            h.push.start(backgroundScope)

            h.changes.emit(h.added(add, PushAdmin))

            assertEquals(h.pushedToJoiner(listOf(genesis, first, add)), h.sent())
        }

    @Test
    fun memberAdded_localIsTheOwnerButAnAdminAdded_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushOwner)
        val genesis = h.genesis()
        val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), genesis)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(add, PushAdmin))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_localIsTheInviterOfAJoin_pushesTheHistoryAndTheJoin() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        val genesis = h.genesis()
        val invite = h.event(PushAdmin, RoomEventPayload.MemberInvite(PushJoiner), genesis)
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), invite)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushAdmin))

        assertEquals(h.pushedToJoiner(listOf(genesis, invite, join)), h.sent())
    }

    @Test
    fun memberAdded_anotherAccountInvitedTheJoiner_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushOwner)
        val genesis = h.genesis()
        val invite = h.event(PushAdmin, RoomEventPayload.MemberInvite(PushJoiner), genesis)
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), invite)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushAdmin))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_openJoinAndLocalIsTheOwner_pushes() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushOwner)
        val genesis = h.genesis()
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), genesis)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushOwner))

        assertEquals(h.pushedToJoiner(listOf(genesis, join)), h.sent())
    }

    @Test
    fun memberAdded_openJoinAndLocalIsAnAdmin_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        val genesis = h.genesis()
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), genesis)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushOwner))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_localAccountItself_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushJoiner)
        val genesis = h.genesis()
        val invite = h.event(PushJoiner, RoomEventPayload.MemberInvite(PushJoiner), genesis)
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), invite)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushAdmin, PushJoiner))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_reAddAfterARemoval_pushesOnlyTheNodesAfterTheRemoval() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        val genesis = h.genesis()
        val firstAdd = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), genesis)
        val before = h.text(firstAdd)
        val removal = h.event(PushAdmin, RoomEventPayload.MemberRemove(PushJoiner, null), before)
        val after = h.text(removal)
        val reAdd = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), after)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(reAdd, PushAdmin, removal = removal))

        assertEquals(h.pushedToJoiner(listOf(after, reAdd)), h.sent())
    }

    @Test
    fun memberAdded_contentMessagesInTheClosure_arePushedWithTheRoomEvents() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        val genesis = h.genesis()
        val text = h.text(genesis)
        val reaction = h.reaction(text, text)
        val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), reaction)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(add, PushAdmin))

        assertEquals(h.pushedToJoiner(listOf(genesis, text, reaction, add)), h.sent())
    }

    @Test
    fun memberAdded_historyOverTheCap_pushesTheNewestOldestFirst() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, pushMax = 2)
        val genesis = h.genesis()
        val first = h.text(genesis)
        val second = h.text(first)
        val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), second)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(add, PushAdmin))

        assertEquals(h.pushedToJoiner(listOf(second, add)), h.sent())
    }

    @Test
    fun memberAdded_inASpaceControlRoom_pushesLikeAnyOtherRoom() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, roomType = RoomType.SPACE_CONTROL)
        val genesis = h.genesis()
        val invite = h.event(PushAdmin, RoomEventPayload.MemberInvite(PushJoiner), genesis)
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), invite)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushAdmin))

        assertEquals(h.pushedToJoiner(listOf(genesis, invite, join)), h.sent())
    }

    @Test
    fun memberAdded_inTheGlobalRoom_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, roomType = RoomType.GLOBAL_CONTROL)
        val genesis = h.genesis()
        val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), genesis)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(add, PushAdmin))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_theMemberIsNoLongerActive_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, joinerStatus = RoomMemberStatus.REMOVED)
        val genesis = h.genesis()
        val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), genesis)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(add, PushAdmin))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_localDoesNotAuthorise_loadsNoEvents() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushOwner)
        val genesis = h.genesis()
        val add = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), genesis)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(add, PushAdmin))

        assertEquals(0, h.messages.closureQueries)
    }

    @Test
    fun memberAdded_noAdmissionRecorded_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), h.genesis())
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.room, PushJoiner, null, null))

        assertEquals(0, h.messages.closureQueries)
        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_previousRemovalOnAnotherBranch_excludesOnlyItsClosure() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        val genesis = h.genesis()
        val shared = h.text(genesis)
        val removal = h.event(PushAdmin, RoomEventPayload.MemberRemove(PushJoiner, null), shared)
        val side = h.text(shared)
        val reAdd = h.event(PushAdmin, RoomEventPayload.MemberAdd(PushJoiner), side)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(reAdd, PushAdmin, removal = removal))

        assertEquals(h.pushedToJoiner(listOf(side, reAdd)), h.sent())
    }
}
