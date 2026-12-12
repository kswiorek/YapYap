package org.yapyap.orchestrator.space

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.routing.router.AccountPushReport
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

    override suspend fun sendMessage(target: AccountId, payload: DagPayload): AccountPushReport {
        sent += target to payload.messageId
        return super.sendMessage(target, payload)
    }
}

private val PushOwner = AccountId("owner")
private val PushAdmin = AccountId("admin")
private val PushJoiner = AccountId("joiner")

/** A control room with an owner, an admin and a just-joined member, and the push as [local]'s device runs it. */
private class PushHarness(local: AccountId, pushMax: Int, private val roomType: RoomType) {
    val control = RoomId(Uuid.random())
    val changes = MutableSharedFlow<RoomStateChange>()
    val rooms = FakeRoomRepository()
    val messages = FakeMessageRepository()
    val carrier = RecordingPushCarrier()
    val push = DefaultSpaceHistoryPush(
        roomChanges = changes,
        roomRepository = rooms,
        messageRepository = messages,
        messageCarrier = carrier,
        localIdentity = FakeLocalIdentity(local),
        config = MutableStateFlow(OrchestratorConfig(spaceHistoryPushMax = pushMax)),
    )

    suspend fun seed() {
        rooms.ensureRoomExists(control, roomType, "Club")
        rooms.upsertMember(control, PushOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE, null)
        rooms.upsertMember(control, PushAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE, null)
        rooms.upsertMember(control, PushJoiner, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
    }

    /** A genesis stand-in, the joiner's invite by [inviter] when there is one, then its join; ids oldest first. */
    suspend fun invitedHistory(inviter: AccountId?): List<MessageId> {
        val genesis = node(PushOwner, RoomEventPayload.MemberJoin(), emptyList(), 1)
        val invite = inviter?.let { node(it, RoomEventPayload.MemberInvite(PushJoiner), listOf(genesis), 2) }
        val join = node(PushJoiner, RoomEventPayload.MemberJoin(), listOf(invite ?: genesis), 3)
        return listOfNotNull(genesis, invite, join)
    }

    private suspend fun node(
        author: AccountId,
        event: RoomEventPayload,
        parents: List<MessageId>,
        second: Long
    ): MessageId {
        val id = MessageId(Uuid.random())
        messages.insert(
            DagPayload.RoomEvent(
                id,
                control,
                author,
                PeerId("device-of-${author.id}"),
                parents,
                epochSeconds(second),
                event.encode()
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return id
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultSpaceHistoryPushTest {
    private suspend fun harness(local: AccountId, pushMax: Int = 500, roomType: RoomType = RoomType.SPACE_CONTROL) =
        PushHarness(local, pushMax, roomType).also { it.seed() }

    @Test
    fun memberAdded_localIsTheInviter_pushesEveryControlNodeOldestFirst() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        val history = h.invitedHistory(inviter = PushAdmin)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertEquals(history.map { PushJoiner to it }, h.carrier.sent)
    }

    @Test
    fun memberAdded_anotherAccountInvited_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushOwner)
        h.invitedHistory(inviter = PushAdmin)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_noInviteAndLocalIsOwner_pushes() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushOwner)
        val history = h.invitedHistory(inviter = null)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertEquals(history.map { PushJoiner to it }, h.carrier.sent)
    }

    @Test
    fun memberAdded_noInviteAndLocalIsAdmin_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin)
        h.invitedHistory(inviter = null)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_historyOverTheCap_pushesTheOldestOnly() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, pushMax = 2)
        val history = h.invitedHistory(inviter = PushAdmin)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertEquals(history.take(2).map { PushJoiner to it }, h.carrier.sent)
    }

    @Test
    fun memberAdded_inAChatRoom_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushAdmin, roomType = RoomType.TEXT_CHANNEL)
        h.invitedHistory(inviter = PushAdmin)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertTrue(h.carrier.sent.isEmpty())
    }

    @Test
    fun memberAdded_localAccountItself_pushesNothing() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(local = PushJoiner)
        h.invitedHistory(inviter = PushJoiner)
        h.push.start(backgroundScope)

        h.changes.emit(RoomStateChange.MemberAdded(h.control, PushJoiner))

        assertTrue(h.carrier.sent.isEmpty())
    }
}
