package org.yapyap.orchestrator.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.testfixtures.FakeCoverage
import org.yapyap.testfixtures.FakeDescriptors
import org.yapyap.testfixtures.FakeReceives
import org.yapyap.orchestrator.file.DefaultFileRequestSource
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.router.DeviceRole
import org.yapyap.testfixtures.FakeIdentities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class RoomVisibilityTest {

    private val world = ChatWorld()
    private val messages = world.messages
    private val visibility = DefaultRoomVisibility(messages, world.rooms)
    private val room = world.room

    @AfterTest
    fun closeDb() = world.close()

    /** A stored node, one per call, chained on [parents]. */
    private suspend fun node(
        sender: AccountId = world.me,
        parents: List<MessageId> = emptyList(),
        inRoom: RoomId = room,
    ): MessageId = world.store(world.text(sender, parents, inRoom)).messageId

    private suspend fun remove(
        name: String,
        at: MessageId,
        inRoom: RoomId = room,
        status: RoomMemberStatus = RoomMemberStatus.REMOVED,
    ): AccountId = AccountId(name).also { world.join(it, inRoom, mask = 0, status = status, removalNode = at) }

    @Test
    fun activeSeesAll_nonMemberSeesNothing_unknownFalse() = runTest {
        val active = world.join(AccountId("visibility-active"))
        val stranger = AccountId("visibility-stranger")
        val m0 = node(active)

        assertTrue(visibility.isVisible(m0, active))
        assertFalse(visibility.isVisible(m0, stranger))
        assertFalse(visibility.isVisible(MessageId(Uuid.random()), active))
        assertFalse(visibility.isVisible(MessageId(Uuid.random()), stranger))
    }

    @Test
    fun removedSeesRemovalAndAncestors_notAfter() = runTest {
        val m0 = node()
        val m1 = node(parents = listOf(m0))
        val removal = node(parents = listOf(m1))
        val removed = remove("visibility-removed", at = removal)
        val after = node(parents = listOf(removal))

        assertTrue(visibility.isVisible(m0, removed))
        assertTrue(visibility.isVisible(m1, removed))
        assertTrue(visibility.isVisible(removal, removed))
        assertFalse(visibility.isVisible(after, removed))
    }

    @Test
    fun bannedAndInvitedWithBoundary_areBounded_withoutBoundary_neverMember() = runTest {
        val seen = node()
        val boundary = node(parents = listOf(seen))
        val after = node(parents = listOf(boundary))

        for (status in listOf(RoomMemberStatus.BANNED, RoomMemberStatus.INVITED)) {
            val account = remove("visibility-$status", at = boundary, status = status)
            assertEquals(VisibilityScope.UpTo(boundary), visibility.scope(room, account), "$status with a boundary")
            assertTrue(visibility.isVisible(seen, account), "$status")
            assertFalse(visibility.isVisible(after, account), "$status")

            val never = world.join(AccountId("visibility-never-$status"), mask = 0, status = status)
            assertEquals(VisibilityScope.None, visibility.scope(room, never), "$status without a boundary")
            assertFalse(visibility.isVisible(seen, never), "$status")
        }
    }

    @Test
    fun scope_activeIsAll_removedIsUpToTheRemoval_strangerIsNone() = runTest {
        val active = world.join(AccountId("scope-active"))
        val removal = node()
        val removed = remove("scope-removed", at = removal)

        assertEquals(VisibilityScope.All, visibility.scope(room, active))
        assertEquals(VisibilityScope.UpTo(removal), visibility.scope(room, removed))
        assertEquals(VisibilityScope.None, visibility.scope(room, AccountId("scope-stranger")))
    }

    @Test
    fun chain1000_removedSeesFirst() = runTest {
        val first = node()
        var last = first
        repeat(999) { last = node(parents = listOf(last)) }
        val removal = node(parents = listOf(last))
        val removed = remove("visibility-removed-1000", at = removal)

        assertTrue(visibility.isVisible(first, removed))
        assertTrue(visibility.isVisible(removal, removed))
        assertTrue(messages.isAncestorOrSelf(first, removal))
    }

    @Test
    fun parity_syncServingAndServeGateAgree() = runTest {
        val active = world.join(AccountId("parity-active"))
        val stranger = AccountId("parity-stranger")
        val m0 = node(active)
        val m1 = node(active, listOf(m0))
        val removal = node(parents = listOf(m1))
        val removed = remove("parity-removed", at = removal)
        val after = node(removed, listOf(removal))

        val provider = DefaultSyncPayloadProvider(
            messages,
            world.pendingSyncs,
            MutableStateFlow(OrchestratorConfig()),
            visibility,
        )
        val descriptors = FakeDescriptors()
        val source = DefaultFileRequestSource(
            messages = messages,
            visibility = visibility,
            receives = FakeReceives(),
            descriptors = descriptors,
            localIdentity = FakeIdentities(localAccountId = active),
            coverage = FakeCoverage(),
            media = FakeMetadataRepository(),
            rooms = world.rooms,
        )

        suspend fun served(message: MessageId, requester: AccountId) = provider.serveSync(
            SyncPayload.Request(room, SyncId(Uuid.random()), missingIds = listOf(message), knownIds = emptyList()),
            requester,
            DeviceRole.USER,
        )

        /** A held file that only [message] refers to. */
        fun fileOf(message: MessageId): FileId {
            val fileId = FileId(Uuid.random().toHexString().padEnd(64, '0'))
            world.database.messageQueries.insertMessageAttachment(message, fileId, "f.bin", null, 1L)
            descriptors.held += fileId
            return fileId
        }

        for ((message, removedSees) in listOf(m0 to true, m1 to true, removal to true, after to false)) {
            // Sync parity: served iff visible.
            assertTrue(served(message, active).any { it.messageId == message }, "active should be served $message")
            assertEquals(removedSees, served(message, removed).any { it.messageId == message }, "removed, $message")
            assertTrue(served(message, stranger).isEmpty(), "stranger sees nothing")

            // Serve-gate parity.
            val fileId = fileOf(message)
            assertTrue(source.canServe(fileId, active), "serve gate active $message")
            assertEquals(removedSees, source.canServe(fileId, removed), "serve gate removed $message")
            assertFalse(source.canServe(fileId, stranger), "serve gate stranger $message")
        }
        // Author included: the author of a referencing message may serve it.
        assertTrue(source.canServe(fileOf(m0), active))
    }

    @Test
    fun scope_removedAccountInADirectRoom_isExceptTheBlockNode() = runTest {
        val direct = world.addRoom(RoomType.DIRECT)
        val block = node(inRoom = direct)
        val blocked = remove("visibility-blocked", at = block, inRoom = direct)

        assertEquals(VisibilityScope.Except(block), visibility.scope(direct, blocked))
    }

    @Test
    fun scope_activeAccountInADirectRoom_seesAll() = runTest {
        val direct = world.addRoom(RoomType.DIRECT)
        val friend = world.join(AccountId("visibility-friend"), direct)

        assertEquals(VisibilityScope.All, visibility.scope(direct, friend))
    }

    @Test
    fun isVisible_blockedAccountInADirectRoom_seesEverythingButTheBlockAndItsDescendants() = runTest {
        val direct = world.addRoom(RoomType.DIRECT)
        val friend = AccountId("visibility-blocked-dm")
        val before = node(friend, inRoom = direct)
        val block = node(world.me, listOf(before), inRoom = direct)
        val descendant = node(world.me, listOf(block), inRoom = direct)
        // Written by the blocked account without seeing the block: a sibling branch, still visible to it.
        val sibling = node(friend, listOf(before), inRoom = direct)
        val blocked = remove(friend.id, at = block, inRoom = direct)

        assertTrue(visibility.isVisible(before, blocked))
        assertTrue(visibility.isVisible(sibling, blocked))
        assertFalse(visibility.isVisible(block, blocked))
        assertFalse(visibility.isVisible(descendant, blocked))
    }

    @Test
    fun isVisible_removedAccountInATextRoom_stillSeesNothingAfterTheRemoval() = runTest {
        val removal = node()
        val sibling = node()
        val removed = remove("visibility-removed-text", at = removal)

        assertEquals(VisibilityScope.UpTo(removal), visibility.scope(room, removed))
        assertFalse(visibility.isVisible(sibling, removed))
    }
}
