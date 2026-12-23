package org.yapyap.orchestrator.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.room.MemberAdmission
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.NoopMessageCarrier
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private class RecordingPushCarrier : NoopMessageCarrier() {
    val sent = mutableListOf<Pair<AccountId, MessageId>>()

    override suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakeOnOffline: Boolean,
    ): AccountPushReport {
        sent += target to payload.messageId
        return super.sendMessage(target, payload, audience, wakeOnOffline)
    }
}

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
private class PushHarness(local: AccountId, pushMax: Int, private val roomType: RoomType) {
    val room = RoomId(Uuid.random())
    val changes = MutableSharedFlow<RoomStateChange>()
    val rooms = FakeRoomRepository()
    val stored = FakeMessageRepository()
    val messages = ClosureCountingMessages(stored)
    val carrier = RecordingPushCarrier()
    val push = DefaultRoomHistoryPush(
        roomChanges = changes,
        roomRepository = rooms,
        messageRepository = messages,
        messageCarrier = carrier,
        localIdentity = FakeLocalIdentity(local),
        config = MutableStateFlow(OrchestratorConfig(historyPushMax = pushMax)),
    )
    private var second = 0L

    suspend fun seed(joinerStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE) {
        rooms.ensureRoomExists(room, roomType, "Club")
        rooms.upsertMember(room, PushOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE, null)
        rooms.upsertMember(room, PushAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE, null)
        rooms.upsertMember(room, PushJoiner, RoomMemberRole.MEMBER, joinerStatus, null)
    }

    suspend fun genesis(): MessageId = node(
        PushOwner,
        RoomEventPayload.RoomCreated(listOf(PushOwner, PushAdmin), "Club", RoomType.TEXT_CHANNEL, null),
        emptyList(),
    )

    suspend fun event(author: AccountId, event: RoomEventPayload, parent: MessageId): MessageId =
        node(author, event, listOf(parent))

    suspend fun text(parent: MessageId): MessageId = store(
        DagPayload.Text(MessageId(Uuid.random()), room, PushOwner, device(PushOwner), listOf(parent), tick(), "hi"),
    )

    suspend fun reaction(target: MessageId, parent: MessageId): MessageId = store(
        DagPayload.Reaction(
            MessageId(Uuid.random()),
            room,
            PushAdmin,
            device(PushAdmin),
            listOf(parent),
            tick(),
            target,
            "+",
            MarkOp.ADD,
        ),
    )

    private suspend fun node(author: AccountId, event: RoomEventPayload, parents: List<MessageId>): MessageId = store(
        DagPayload.RoomEvent(
            MessageId(Uuid.random()), room, author, device(author), parents, tick(), event.encode(),
        ),
    )

    private suspend fun store(payload: DagPayload): MessageId {
        stored.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return payload.messageId
    }

    private fun device(account: AccountId) = PeerId("device-of-${account.id}")

    private fun tick() = epochSeconds(++second)

    /** The change the fold emits when [admittedAt] (authorised by [authorisers]) made the joiner `ACTIVE`. */
    fun added(admittedAt: MessageId, vararg authorisers: AccountId, removal: MessageId? = null) =
        RoomStateChange.MemberAdded(room, PushJoiner, MemberAdmission(admittedAt, authorisers.toSet()), removal)

    fun pushedToJoiner(ids: List<MessageId>) = ids.map { PushJoiner to it }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultRoomHistoryPushTest {
    private suspend fun harness(
        local: AccountId,
        pushMax: Int = 500,
        roomType: RoomType = RoomType.TEXT_CHANNEL,
        joinerStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    ) = PushHarness(local, pushMax, roomType).also { it.seed(joinerStatus) }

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

            assertEquals(h.pushedToJoiner(listOf(genesis, first, add)), h.carrier.sent)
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

        assertEquals(h.pushedToJoiner(listOf(genesis, invite, join)), h.carrier.sent)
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

        assertEquals(h.pushedToJoiner(listOf(genesis, join)), h.carrier.sent)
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

        assertEquals(h.pushedToJoiner(listOf(after, reAdd)), h.carrier.sent)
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

        assertEquals(h.pushedToJoiner(listOf(genesis, text, reaction, add)), h.carrier.sent)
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

        assertEquals(h.pushedToJoiner(listOf(second, add)), h.carrier.sent)
    }

    @Test
    fun memberAdded_inASpaceControlRoom_pushesLikeAnyOtherRoom() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, roomType = RoomType.SPACE_CONTROL)
        val genesis = h.genesis()
        val invite = h.event(PushAdmin, RoomEventPayload.MemberInvite(PushJoiner), genesis)
        val join = h.event(PushJoiner, RoomEventPayload.MemberJoin(), invite)
        h.push.start(backgroundScope)

        h.changes.emit(h.added(join, PushAdmin))

        assertEquals(h.pushedToJoiner(listOf(genesis, invite, join)), h.carrier.sent)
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

        assertEquals(h.pushedToJoiner(listOf(side, reAdd)), h.carrier.sent)
    }
}
