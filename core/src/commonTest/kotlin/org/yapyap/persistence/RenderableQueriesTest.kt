package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
class RenderableQueriesTest {

    private val world = ChatWorld()
    private val messages = world.messages
    private val room = world.room
    private val removed = AccountId("removed-account")

    @AfterTest
    fun closeDb() = world.close()

    private val start = MessageCursor(epochSeconds(0L), MessageId(Uuid.NIL))

    private suspend fun feed(limit: Int = 10) = idsOf(messages.renderableMessagesInRoom(room, limit))

    /** A message of the member to be removed, then the removal node that ends the membership. */
    private suspend fun removedMemberEra(): Pair<DagPayload.Text, DagPayload.Text> {
        world.join()
        val era = world.store(world.text(removed))
        // The removal node is a plain Text stand-in here: the query only reads ids
        // and edges (in production it is a RoomEvent, filtered later by display type).
        val removal = world.store(world.text(removed, listOf(era.messageId)))
        world.remove(removed, removal.messageId)
        return era to removal
    }

    @Test
    fun renderablePage_activeAuthor_renders_newestFirst() = runTest {
        world.join()
        val old = world.store(world.text())
        val new = world.store(world.text(parents = listOf(old.messageId)))

        assertEquals(listOf(new.messageId, old.messageId), feed())
    }

    @Test
    fun renderablePage_removedAuthor_inClosure_renders_outOfClosure_hidden() = runTest {
        val (era, removal) = removedMemberEra()
        // Provably post-removal (descends from the removal node).
        world.store(world.text(removed, listOf(removal.messageId)))
        // Backdated forgery (chained onto pre-removal history, concurrent with the removal).
        world.store(world.text(removed, listOf(era.messageId)))

        // Member-era history renders (newest first); post-removal and backdated hide.
        assertEquals(listOf(removal.messageId, era.messageId), feed())
    }

    @Test
    fun renderablePage_hiddenRows_doNotConsumePageBudget() = runTest {
        val (era, removal) = removedMemberEra()
        // Hidden rows interleaved newest-first between the two visible rows.
        world.store(world.text(removed, listOf(removal.messageId)))
        world.store(world.text(removed, listOf(era.messageId)))

        // Limit 2 still returns both visible rows — hidden rows are filtered by
        // WHERE, so pagination has no holes.
        assertEquals(listOf(removal.messageId, era.messageId), feed(limit = 2))
    }

    @Test
    fun renderablePage_neverMember_rejected_nodelessRemoval_hidden() = runTest {
        val (era, _) = removedMemberEra()

        // Never-member (no row): hidden.
        val stranger = world.store(world.text(AccountId("stranger")))
        // REJECTED verdict from an ACTIVE author: hidden by the verdict filter.
        val forged = world.store(world.text(), VerificationState.REJECTED)
        // REMOVED row without a defining node (should not exist; fail closed).
        val nodeless = world.join(AccountId("nodeless-account"), status = RoomMemberStatus.REMOVED, mask = 0)
        val nodelessMsg = world.store(world.text(nodeless))

        val page = feed()
        assertTrue(stranger.messageId !in page)
        assertTrue(forged.messageId !in page)
        assertTrue(nodelessMsg.messageId !in page)
        assertTrue(era.messageId in page)
    }

    @Test
    fun isRenderable_matches_page_predicate() = runTest {
        val (era, removal) = removedMemberEra()
        val post = world.store(world.text(removed, listOf(removal.messageId)))
        val stranger = world.store(world.text(AccountId("stranger")))

        assertTrue(messages.isRenderable(room, era.messageId))
        assertFalse(messages.isRenderable(room, post.messageId))
        assertFalse(messages.isRenderable(room, stranger.messageId))
        // Missing id and wrong room fail closed.
        assertFalse(messages.isRenderable(room, MessageId(Uuid.random())))
        assertFalse(messages.isRenderable(RoomId(Uuid.random()), era.messageId))
    }

    /** An ACTIVE member's room with one visible root message. */
    private suspend fun activeRoom(): MessageId {
        world.join()
        return world.store(world.text(body = "hi")).messageId
    }

    private suspend fun storeUnsupported(node: DagPayload) = world.store(node, VerificationState.UNSUPPORTED)

    @Test
    fun renderablePageDesc_unsupportedRow_isHidden() = runTest {
        val root = activeRoom()
        storeUnsupported(world.text())

        assertEquals(listOf(root), feed())
    }

    @Test
    fun renderablePageAsc_unsupportedRow_isHidden() = runTest {
        val root = activeRoom()
        storeUnsupported(world.text())

        assertEquals(listOf(root), idsOf(messages.renderableMessagesInRoomAfter(room, 10, start)))
    }

    @Test
    fun renderableThreadPageDesc_unsupportedRow_isHidden() = runTest {
        val root = activeRoom()
        val visible = world.store(world.text(threadRoot = root))
        storeUnsupported(world.text(threadRoot = root))

        assertEquals(listOf(visible.messageId), idsOf(messages.renderableThreadMessages(room, root, limit = 10)))
    }

    @Test
    fun renderableThreadPageAsc_unsupportedRow_isHidden() = runTest {
        val root = activeRoom()
        val visible = world.store(world.text(threadRoot = root))
        storeUnsupported(world.text(threadRoot = root))

        val page = messages.renderableThreadMessagesAfter(room, root, limit = 10, cursor = start)

        assertEquals(listOf(visible.messageId), idsOf(page))
    }

    @Test
    fun threadSummaries_unsupportedRow_isNotCounted() = runTest {
        val root = activeRoom()
        world.store(world.text(threadRoot = root))
        storeUnsupported(world.text(threadRoot = root))

        assertEquals(1, messages.threadSummaries(room).single().replyCount)
    }

    @Test
    fun isRenderable_unsupportedRow_isFalse() = runTest {
        val root = activeRoom()
        val hidden = storeUnsupported(world.text())

        assertTrue(messages.isRenderable(room, root))
        assertFalse(messages.isRenderable(room, hidden.messageId))
    }

    @Test
    fun renderableCallNodes_unsupportedRow_isHidden() = runTest {
        activeRoom()
        val visible = world.store(world.call())
        storeUnsupported(world.call())

        assertEquals(listOf(visible.messageId), messages.renderableCallNodes(room).map { it.messageId })
    }

    @Test
    fun renderableCallNodes_opaqueCallRow_isNotACallLine() = runTest {
        activeRoom()
        val readable = world.call()
        val opaque = DagPayload.decode(world.call().encodeNode(bodyVersion = 2, body = byteArrayOf(0, 0)))
        assertIs<DagPayload.Opaque>(opaque)
        world.store(readable, opaque)

        assertEquals(listOf(readable.messageId), messages.renderableCallNodes(room).map { it.messageId })
    }

    @Test
    fun renderable_invalidAuthorization_isHiddenFromEveryRenderableRead() = runTest {
        val threadRoot = activeRoom()
        val kept = world.text(body = "hi")
        val keptInThread = world.text(body = "hi", threadRoot = threadRoot)
        val invalid = world.text(body = "hi")
        val invalidInThread = world.text(body = "hi", threadRoot = threadRoot)
        world.store(kept, keptInThread, invalid, invalidInThread)
        messages.updateAuthorizationNow(
            listOf(invalid.messageId, invalidInThread.messageId),
            MessageAuthorization.INVALID
        )
        messages.updateAuthorizationNow(listOf(kept.messageId), MessageAuthorization.VALID)
        val afterRoot = MessageCursor(epochSeconds(1L), threadRoot)

        assertEquals(listOf(kept.messageId, threadRoot), feed())
        assertEquals(
            listOf(kept.messageId),
            idsOf(messages.renderableMessagesInRoomAfter(room, 10, afterRoot)),
        )
        assertEquals(
            listOf(keptInThread.messageId),
            idsOf(messages.renderableThreadMessages(room, threadRoot, 10)),
        )
        assertEquals(
            listOf(keptInThread.messageId),
            idsOf(messages.renderableThreadMessagesAfter(room, threadRoot, 10, afterRoot)),
        )
        assertEquals(1, messages.threadSummaries(room).single().replyCount)
        assertEquals(
            setOf(threadRoot, kept.messageId, keptInThread.messageId),
            idsOf(messages.searchRenderable("hi", room, null, 10)).toSet(),
        )
        assertFalse(messages.isRenderable(room, invalid.messageId))
        assertTrue(messages.isRenderable(room, kept.messageId))
    }

    @Test
    fun renderable_reactionAndPinRows_neverAppear() = runTest {
        world.join()
        val root = world.store(world.text(body = "hi"))
        val text = world.store(world.text(body = "hi"))
        val reaction = world.reaction(text.messageId, parents = listOf(text.messageId), key = "hi")
        val pin = world.pin(text.messageId, parents = listOf(reaction.messageId))
        world.store(reaction, pin)

        val texts = setOf(root.messageId, text.messageId)
        assertEquals(texts, feed().toSet())
        assertEquals(texts, idsOf(messages.searchRenderable("hi", room, null, 10)).toSet())
        assertEquals(2, feed().size)
        assertFalse(messages.isRenderable(room, reaction.messageId))
        assertFalse(messages.isRenderable(room, pin.messageId))
    }
}
