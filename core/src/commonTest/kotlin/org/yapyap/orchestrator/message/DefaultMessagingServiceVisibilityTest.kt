package org.yapyap.orchestrator.message

import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** Who may see a message, one test per way a message can be shown, on the app's SQL (docs/modules/room events.md §3). */
class DefaultMessagingServiceVisibilityTest {
    @Test
    fun roomPreview_returnsNewestVisibleMessage() = messagingTest {
        seedText(localAccount, "old", tick = 1L)
        seedText(remoteAccount, "new", tick = 2L)

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        assertEquals(remoteAccount, preview.senderAccountId)
        val item = preview.item
        assertEquals("new", assertIs<MessageDisplayItem.Text>(item).text)
        assertEquals(epochSeconds(2L), preview.timestamp)
    }

    @Test
    fun getMessage_neverMemberAuthor_returnsNull() = messagingTest {
        val visible = seedText(remoteAccount, "member", tick = 1L)
        val hidden = seedText(stranger, "stranger", tick = 2L)

        assertNotNull(service.getMessage(visible.messageId))
        assertNull(service.getMessage(hidden.messageId))
    }

    @Test
    fun search_mapsHitsToDisplayItems_inRoom_andSkipsHiddenOnes() = messagingTest {
        val older = seedText(remoteAccount, "the needle in a haystack", tick = 1L)
        val newer = seedText(remoteAccount, "another needle", tick = 2L)
        seedText(remoteAccount, "hay only", tick = 3L)
        seedText(stranger, "stranger needle", tick = 4L)
        seedText(remoteAccount, "rejected needle", tick = 5L, state = VerificationState.REJECTED)

        val page = service.search("needle", roomId)
        val hits = page.hits

        assertEquals(listOf(newer.messageId, older.messageId), hits.map { it.item.messageId })
        assertEquals(roomId, hits.first().roomId)
        assertEquals(
            MessageSearchHit(
                roomId,
                MessageDisplayItem.Text(
                    messageId = older.messageId,
                    accountId = remoteAccount,
                    timestamp = older.createdAt,
                    text = "the needle in a haystack",
                    attachments = emptyList(),
                ),
            ),
            hits.last(),
        )
        assertNull(page.next)
        assertEquals(SearchTerms.of("needle"), page.terms)
        assertEquals(hits, service.search("needle").hits)
        assertEquals(emptyList(), service.search("   ").hits)
        assertEquals(emptyList(), service.search("needle", RoomId(Uuid.random())).hits)
    }

    @Test
    fun search_fullPage_continuesStrictlyAfterItsCursorUntilTheLastPage() = messagingTest {
        val oldest = seedText(remoteAccount, "needle one", tick = 1L)
        val middle = seedText(remoteAccount, "needle two", tick = 2L)
        val newest = seedText(remoteAccount, "needle three", tick = 3L)

        val first = service.search("needle", roomId, limit = 2)
        val second = service.search("needle", roomId, after = first.next, limit = 2)

        assertEquals(listOf(newest.messageId, middle.messageId), first.hits.map { it.item.messageId })
        assertNotNull(first.next)
        assertEquals(listOf(oldest.messageId), second.hits.map { it.item.messageId })
        assertNull(second.next)
    }

    @Test
    fun search_limitOutsideTheAllowedRange_isRejected() = messagingTest {
        seedText(remoteAccount, "needle", tick = 1L)

        for (bad in listOf(-1, 0, 201)) {
            assertFailsWith<IllegalArgumentException>("limit $bad") { service.search("needle", roomId, limit = bad) }
        }
        assertEquals(1, service.search("needle", roomId, limit = 200).hits.size)
    }

    @Test
    fun roomPreview_skipsNeverMemberMessages() = messagingTest {
        // Negative test (d3): the newest message is VERIFIED stranger-injection
        // content — no room_members row — and must never surface as the preview.
        seedText(remoteAccount, "member says hi", tick = 1L)
        seedText(stranger, "stranger smuggles", tick = 2L)

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        assertEquals(remoteAccount, preview.senderAccountId)
        val item = preview.item
        assertEquals("member says hi", assertIs<MessageDisplayItem.Text>(item).text)
    }

    @Test
    fun roomPreview_removedMemberInClosureMessage_renders() = messagingTest {
        // Member-era history renders: the message is an ancestor of the removal
        // node, so it is inside the removal boundary (no badge anymore — the
        // boundary is the whole rule).
        val era = seedText(remoteAccount, "before i left", tick = 1L)
        seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertEquals("before i left", assertIs<MessageDisplayItem.Text>(item).text)
    }

    @Test
    fun roomPreview_removedMemberPostRemovalOnly_returnsNull() = messagingTest {
        // Negative test (d3): the only text from the removed author provably
        // postdates the removal (descends from the removal node) — hidden, and
        // the removal event itself has no display item, so nothing renders.
        val removal = seedRemoval(remoteAccount, parents = emptyList(), tick = 2L)
        seedText(remoteAccount, "post removal spam", tick = 3L, prevIds = listOf(removal.messageId))

        assertNull(service.roomPreview(roomId))
    }

    @Test
    fun roomPreview_removedMemberBackdatedMessage_hidden() = messagingTest {
        // Negative test (d3): a backdated forgery chains onto pre-removal tips but
        // is concurrent with the removal — not its ancestor — so it hides and the
        // preview falls back to the member-era message.
        val era = seedText(remoteAccount, "era", tick = 1L)
        seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)
        seedText(remoteAccount, "backdated forgery", tick = 3L, prevIds = listOf(era.messageId))

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertEquals("era", assertIs<MessageDisplayItem.Text>(item).text)
    }

    @Test
    fun removedMemberOrphan_hiddenInWindow_stillHiddenAfterChaining_visibleAfterReAdd() =
        messagingTest {
            val era = seedText(remoteAccount, "era", tick = 1L)
            seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)

            val window = service.openRoom(roomId, initialPageSize = 100)
            advanceUntilIdle()
            assertEquals(1, window.displayItems.value.size)

            // Orphan from the removed author with a fabricated missing parent:
            // hidden from the live window (no text, no gap indicator).
            val fabricated = MessageId(Uuid.random())
            val orphan = incomingText("orphaned spam", listOf(fabricated), tick = 3L)
            receive(orphan)
            advanceUntilIdle()

            assertEquals(1, window.displayItems.value.size)
            assertEquals("era", (window.displayItems.value[0] as MessageDisplayItem.Text).text)
            assertFalse(world.messages.isRenderable(roomId, orphan.messageId))

            // The missing parent arrives and the orphan chains — still outside the
            // removal closure (the closure is frozen at the removal node), so still
            // hidden.
            val lateParent = incomingText("late parent", listOf(era.messageId), id = fabricated, tick = 4L)
            world.store(lateParent)
            assertFalse(world.messages.isRenderable(roomId, orphan.messageId))
            assertFalse(world.messages.isRenderable(roomId, lateParent.messageId))

            // Re-add reveals everything again — nothing was lost.
            reAdd(remoteAccount)
            assertTrue(world.messages.isRenderable(roomId, orphan.messageId))
            window.close()
        }

    @Test
    fun removedMemberReAdded_messagesVisibleAgain() = messagingTest {
        val era = seedText(remoteAccount, "era", tick = 1L)
        val removal = seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)
        seedText(remoteAccount, "post removal", tick = 3L, prevIds = listOf(removal.messageId))

        // While removed, the newest visible message is the member-era one.
        assertEquals("era", ((service.roomPreview(roomId)!!.item) as MessageDisplayItem.Text).text)

        reAdd(remoteAccount)

        assertEquals("post removal", ((service.roomPreview(roomId)!!.item) as MessageDisplayItem.Text).text)
    }

    @Test
    fun roomPreview_skipsRejected_returnsPending() = messagingTest {
        // The page read is verdict-filtered exactly as before (PENDING renders
        // per the sprint-2 orphan UX; REJECTED never does).
        seedText(remoteAccount, "pending identity", tick = 1L, state = VerificationState.PENDING)
        seedText(remoteAccount, "proven forgery", tick = 2L, state = VerificationState.REJECTED)

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertEquals("pending identity", assertIs<MessageDisplayItem.Text>(item).text)
    }

    @Test
    fun roomPreview_allHidden_returnsNull() = messagingTest {
        seedText(stranger, "nobody vouches", tick = 1L)

        assertNull(service.roomPreview(roomId))
    }

    @Test
    fun roomPreview_passesFullTextToGui() = messagingTest {
        // Truncation is a GUI concern: the service hands over the full text.
        val long = "x".repeat(120)
        seedText(remoteAccount, long, tick = 1L)

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertEquals(long, assertIs<MessageDisplayItem.Text>(item).text)
    }

    @Test
    fun roomPreview_deferredMember_convergesWhenRowLands() = messagingTest {
        // The author's account row has not landed yet: no room_members row, so
        // the (genuine, VERIFIED) message hides exactly like a never-member's.
        val latecomer = AccountId("msg-latecomer")
        seedText(latecomer, "i was here all along", tick = 1L)
        assertNull(service.roomPreview(roomId))

        // GLOBAL commit lands the identity; the re-fold commits the member row.
        world.join(latecomer)

        val preview = service.roomPreview(roomId)
        assertNotNull(preview)
        val item = preview.item
        assertEquals("i was here all along", assertIs<MessageDisplayItem.Text>(item).text)
    }
}
