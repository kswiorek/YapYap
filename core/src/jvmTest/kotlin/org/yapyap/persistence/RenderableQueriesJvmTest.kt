package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * SQL contract for the removal-boundary display policy (docs/modules/room events.md §3):
 * the renderable page query and the single-message render check share one
 * recursive CTE over `message_parents` joined against `room_members` — ACTIVE
 * authors render, REMOVED authors render only inside their removal node's
 * ancestor closure, never-members never render. The fakes mirror this predicate;
 * these tests pin the real SQL (CTE shape, the `IS NOT NULL` guard, the verdict
 * filter, hole-free pagination).
 */
class RenderableQueriesJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private fun textIn(
        roomId: RoomId,
        sender: AccountId,
        tick: Long,
        parents: List<MessageId> = emptyList(),
    ): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = sender,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = parents,
            createdAt = epochSeconds(tick),
            text = "hi",
        )

    private suspend fun DefaultMessageRepository.seedLinked(msg: DagPayload.Text) {
        insert(
            msg,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
    }

    /** Room with an ACTIVE fixture member and a REMOVED member; returns the removal node id. */
    private suspend fun seedRemovalBoundary(
        messages: DefaultMessageRepository,
        rooms: DefaultRoomRepository,
        room: RoomId,
        removed: AccountId,
        eraParents: List<MessageId>,
    ): MessageId {
        seedLocalAccountAndDevice(connection!!.database, FixtureAccountId, FixtureDevicePeerId)
        DefaultIdentityStore(connection!!.database, DeviceType.DESKTOP).upsertChainAccount(
            removed, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, "removed",
        )
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "boundary")
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(connection!!.database, room, FixtureAccountId)
        // The removal node is a plain Text stand-in here: the query only reads ids
        // and edges (in production it is a RoomEvent, filtered later by display type).
        val removal = textIn(room, removed, 2L, eraParents)
        messages.seedLinked(removal)
        rooms.upsertMember(room, removed, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal.messageId)
        seedRemovalBoundaries(connection!!.database, room, removed, removal.messageId)
        return removal.messageId
    }

    @Test
    fun renderablePage_activeAuthor_renders_newestFirst() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "active")
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, room, FixtureAccountId)

        val old = textIn(room, FixtureAccountId, 1L)
        val new = textIn(room, FixtureAccountId, 2L, listOf(old.messageId))
        messages.seedLinked(old)
        messages.seedLinked(new)

        val page = messages.renderableMessagesInRoom(room, 10)
        assertEquals(listOf(new.messageId, old.messageId), page.map { it.payload.messageId })
    }

    @Test
    fun renderablePage_removedAuthor_inClosure_renders_outOfClosure_hidden() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        val removed = AccountId("removed-account")
        // The room row must exist before any message row (messages FK).
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "boundary")
        val era = textIn(room, removed, 1L)
        messages.seedLinked(era)
        val removal = seedRemovalBoundary(messages, rooms, room, removed, listOf(era.messageId))
        // Provably post-removal (descends from the removal node).
        val post = textIn(room, removed, 3L, listOf(removal))
        messages.seedLinked(post)
        // Backdated forgery (chained onto pre-removal history, concurrent with the removal).
        val backdated = textIn(room, removed, 4L, listOf(era.messageId))
        messages.seedLinked(backdated)

        val page = messages.renderableMessagesInRoom(room, 10).map { it.payload.messageId }

        // Member-era history renders (newest first); post-removal and backdated hide.
        assertEquals(listOf(removal, era.messageId), page)
        assertTrue(post.messageId !in page)
        assertTrue(backdated.messageId !in page)
    }

    @Test
    fun renderablePage_hiddenRows_doNotConsumePageBudget() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        val removed = AccountId("removed-account")
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "holes")
        val era = textIn(room, removed, 1L)
        messages.seedLinked(era)
        val removal = seedRemovalBoundary(messages, rooms, room, removed, listOf(era.messageId))
        // Hidden rows interleaved newest-first between the two visible rows.
        messages.seedLinked(textIn(room, removed, 3L, listOf(removal)))
        messages.seedLinked(textIn(room, removed, 4L, listOf(era.messageId)))

        // Limit 2 still returns both visible rows — hidden rows are filtered by
        // WHERE, so pagination has no holes.
        val page = messages.renderableMessagesInRoom(room, 2).map { it.payload.messageId }
        assertEquals(listOf(removal, era.messageId), page)
    }

    @Test
    fun renderablePage_neverMember_rejected_nodelessRemoval_hidden() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        val removed = AccountId("removed-account")
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "hidden")
        val era = textIn(room, removed, 1L)
        messages.seedLinked(era)
        seedRemovalBoundary(messages, rooms, room, removed, listOf(era.messageId))

        // Never-member (no row): hidden.
        val stranger = textIn(room, AccountId("stranger"), 5L)
        messages.seedLinked(stranger)
        // REJECTED verdict from an ACTIVE author: hidden by the verdict filter.
        val forged = textIn(room, FixtureAccountId, 6L)
        messages.insert(
            forged,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.REJECTED,
        )
        // REMOVED row without a defining node (should not exist; fail closed).
        val nodeless = AccountId("nodeless-account")
        DefaultIdentityStore(db, DeviceType.DESKTOP).upsertChainAccount(
            nodeless, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, "nodeless",
        )
        rooms.upsertMember(room, nodeless, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, null)
        val nodelessMsg = textIn(room, nodeless, 7L)
        messages.seedLinked(nodelessMsg)

        val page = messages.renderableMessagesInRoom(room, 10).map { it.payload.messageId }
        assertTrue(stranger.messageId !in page)
        assertTrue(forged.messageId !in page)
        assertTrue(nodelessMsg.messageId !in page)
        assertTrue(era.messageId in page)
    }

    @Test
    fun isRenderable_matches_page_predicate() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        val removed = AccountId("removed-account")
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "renderable")
        val era = textIn(room, removed, 1L)
        messages.seedLinked(era)
        val removal = seedRemovalBoundary(messages, rooms, room, removed, listOf(era.messageId))
        val post = textIn(room, removed, 3L, listOf(removal))
        messages.seedLinked(post)
        val stranger = textIn(room, AccountId("stranger"), 4L)
        messages.seedLinked(stranger)

        assertTrue(messages.isRenderable(room, era.messageId))
        assertFalse(messages.isRenderable(room, post.messageId))
        assertFalse(messages.isRenderable(room, stranger.messageId))
        // Missing id and wrong room fail closed.
        assertFalse(messages.isRenderable(room, MessageId(Uuid.random())))
        assertFalse(messages.isRenderable(RoomId(Uuid.random()), era.messageId))
    }

    private suspend fun seedActiveRoom(): Triple<DefaultMessageRepository, RoomId, MessageId> {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "unsupported")
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, room, FixtureAccountId)
        val root = textIn(room, FixtureAccountId, 1L)
        messages.seedLinked(root)
        return Triple(messages, room, root.messageId)
    }

    private suspend fun DefaultMessageRepository.seedUnsupported(msg: DagPayload) {
        insert(msg, isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.UNSUPPORTED)
    }

    private fun threadText(room: RoomId, tick: Long, threadRoot: MessageId) =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = emptyList(),
            createdAt = epochSeconds(tick),
            text = "t$tick",
            threadRoot = threadRoot,
        )

    private fun callIn(room: RoomId, tick: Long) = DagPayload.Call(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = FixtureAccountId,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(tick),
        change = CallChange.JOINED,
        boundary = true,
        authorSignature = byteArrayOf(1),
    )

    @Test
    fun renderablePageDesc_unsupportedRow_isHidden() = runTest {
        val (messages, room, root) = seedActiveRoom()
        messages.seedUnsupported(textIn(room, FixtureAccountId, 2L))

        assertEquals(listOf(root), messages.renderableMessagesInRoom(room, 10).map { it.payload.messageId })
    }

    @Test
    fun renderablePageAsc_unsupportedRow_isHidden() = runTest {
        val (messages, room, root) = seedActiveRoom()
        messages.seedUnsupported(textIn(room, FixtureAccountId, 2L))

        val page =
            messages.renderableMessagesInRoomAfter(room, 10, MessageCursor(epochSeconds(0L), MessageId(Uuid.NIL)))

        assertEquals(listOf(root), page.map { it.payload.messageId })
    }

    @Test
    fun renderableThreadPageDesc_unsupportedRow_isHidden() = runTest {
        val (messages, room, root) = seedActiveRoom()
        val visible = threadText(room, 2L, root)
        messages.seedLinked(visible)
        messages.seedUnsupported(threadText(room, 3L, root))

        val page = messages.renderableThreadMessages(room, root, limit = 10)

        assertEquals(listOf(visible.messageId), page.map { it.payload.messageId })
    }

    @Test
    fun renderableThreadPageAsc_unsupportedRow_isHidden() = runTest {
        val (messages, room, root) = seedActiveRoom()
        val visible = threadText(room, 2L, root)
        messages.seedLinked(visible)
        messages.seedUnsupported(threadText(room, 3L, root))

        val page = messages.renderableThreadMessagesAfter(
            room, root, limit = 10, cursor = MessageCursor(epochSeconds(0L), MessageId(Uuid.NIL)),
        )

        assertEquals(listOf(visible.messageId), page.map { it.payload.messageId })
    }

    @Test
    fun threadSummaries_unsupportedRow_isNotCounted() = runTest {
        val (messages, room, root) = seedActiveRoom()
        messages.seedLinked(threadText(room, 2L, root))
        messages.seedUnsupported(threadText(room, 3L, root))

        assertEquals(1, messages.threadSummaries(room).single().replyCount)
    }

    @Test
    fun isRenderable_unsupportedRow_isFalse() = runTest {
        val (messages, room, root) = seedActiveRoom()
        val hidden = textIn(room, FixtureAccountId, 2L)
        messages.seedUnsupported(hidden)

        assertTrue(messages.isRenderable(room, root))
        assertFalse(messages.isRenderable(room, hidden.messageId))
    }

    @Test
    fun renderableCallNodes_unsupportedRow_isHidden() = runTest {
        val (messages, room, _) = seedActiveRoom()
        val visible = callIn(room, 2L)
        messages.insert(
            visible,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )
        messages.seedUnsupported(callIn(room, 3L))

        assertEquals(listOf(visible.messageId), messages.renderableCallNodes(room).map { it.messageId })
    }

    @Test
    fun renderableCallNodes_opaqueCallRow_isNotACallLine() = runTest {
        val (messages, room, _) = seedActiveRoom()
        val readable = callIn(room, 2L)
        val opaque = DagPayload.decode(callIn(room, 3L).encodeNode(bodyVersion = 2, body = byteArrayOf(0, 0)))
        assertTrue(opaque is DagPayload.Opaque)
        messages.insert(
            readable,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )
        messages.insert(
            opaque,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )

        assertEquals(listOf(readable.messageId), messages.renderableCallNodes(room).map { it.messageId })
    }

    @Test
    fun renderable_invalidAuthorization_isHiddenFromEveryRenderableRead() = runTest {
        val (messages, room, threadRootId) = seedActiveRoom()
        val kept = textIn(room, FixtureAccountId, 2L)
        val keptInThread = textIn(room, FixtureAccountId, 3L).copy(threadRoot = threadRootId)
        val invalid = textIn(room, FixtureAccountId, 4L)
        val invalidInThread = textIn(room, FixtureAccountId, 5L).copy(threadRoot = threadRootId)
        listOf(kept, keptInThread, invalid, invalidInThread).forEach { messages.seedLinked(it) }
        messages.updateAuthorizationNow(
            listOf(invalid.messageId, invalidInThread.messageId),
            MessageAuthorization.INVALID
        )
        messages.updateAuthorizationNow(listOf(kept.messageId), MessageAuthorization.VALID)

        assertEquals(
            listOf(kept.messageId, threadRootId),
            messages.renderableMessagesInRoom(room, 10).map { it.payload.messageId },
        )
        assertEquals(
            listOf(kept.messageId),
            messages.renderableMessagesInRoomAfter(room, 10, MessageCursor(epochSeconds(1L), threadRootId))
                .map { it.payload.messageId },
        )
        assertEquals(
            listOf(keptInThread.messageId),
            messages.renderableThreadMessages(room, threadRootId, 10).map { it.payload.messageId },
        )
        assertEquals(
            listOf(keptInThread.messageId),
            messages.renderableThreadMessagesAfter(
                room, threadRootId, 10, MessageCursor(epochSeconds(1L), threadRootId),
            ).map { it.payload.messageId },
        )
        assertEquals(1, messages.threadSummaries(room).single().replyCount)
        assertEquals(
            setOf(threadRootId, kept.messageId, keptInThread.messageId),
            messages.searchRenderable("hi", room, null, 10).map { it.payload.messageId }.toSet(),
        )
        assertFalse(messages.isRenderable(room, invalid.messageId))
        assertTrue(messages.isRenderable(room, kept.messageId))
    }

    @Test
    fun renderable_reactionAndPinRows_neverAppear() = runTest {
        val (messages, room, rootId) = seedActiveRoom()
        val text = textIn(room, FixtureAccountId, 1L)
        messages.seedLinked(text)
        val reaction = DagPayload.Reaction(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = listOf(text.messageId),
            createdAt = epochSeconds(2L),
            target = text.messageId,
            key = "hi",
            op = MarkOp.ADD,
        )
        val pin = DagPayload.Pin(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = listOf(reaction.messageId),
            createdAt = epochSeconds(3L),
            target = text.messageId,
            op = MarkOp.ADD,
        )
        listOf(reaction, pin).forEach {
            messages.insert(
                it,
                isOrphaned = false,
                ancestryComplete = true,
                verificationState = VerificationState.VERIFIED
            )
        }

        val texts = setOf(rootId, text.messageId)
        assertEquals(texts, messages.renderableMessagesInRoom(room, 10).map { it.payload.messageId }.toSet())
        assertEquals(texts, messages.searchRenderable("hi", room, null, 10).map { it.payload.messageId }.toSet())
        assertEquals(2, messages.renderableMessagesInRoom(room, 10).size)
        assertFalse(messages.isRenderable(room, reaction.messageId))
        assertFalse(messages.isRenderable(room, pin.messageId))
    }
}
