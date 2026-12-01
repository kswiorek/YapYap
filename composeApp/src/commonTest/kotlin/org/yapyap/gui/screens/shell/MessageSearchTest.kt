package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class MessageSearchTest {

    private val alice = AccountId("alice")

    private fun text(body: String, at: Long) =
        MessageDisplayItem.Text(MessageId(Uuid.random()), alice, Instant.fromEpochSeconds(at), body, emptyList())

    @Test
    fun searchMessages_blankQuery_matchesNothing() {
        assertTrue(searchMessages(listOf(text("hello", 1)), "   ").isEmpty())
    }

    @Test
    fun searchMessages_differentCase_matches() {
        val hits = searchMessages(listOf(text("Hello World", 1)), "wORLD")

        assertEquals(listOf("Hello World"), hits.map { it.excerpt })
        assertEquals(listOf(6..10), hits.single().matches)
    }

    @Test
    fun searchMessages_formattedText_matchesPlainText() {
        val hits = searchMessages(listOf(text("this is **bold** text", 1)), "bold text")

        assertEquals(1, hits.size)
    }

    @Test
    fun searchMessages_manyHits_areNewestFirst() {
        val old = text("cat", 1)
        val new = text("a cat", 9)
        val mid = text("cat again", 5)

        val hits = searchMessages(listOf(old, new, mid), "cat")

        assertEquals(listOf(new, mid, old), hits.map { it.item })
    }

    @Test
    fun searchMessages_gapAndNonMatching_areSkipped() {
        val gap = MessageDisplayItem.Gap(MessageId(Uuid.random()), alice, Instant.fromEpochSeconds(2), emptyList())

        val hits = searchMessages(listOf(gap, text("nothing here", 3)), "cat")

        assertTrue(hits.isEmpty())
    }

    @Test
    fun searchMessages_repeatedMatch_marksEveryOccurrence() {
        val hit = searchMessages(listOf(text("ab AB ab", 1)), "ab").single()

        assertEquals(listOf(0..1, 3..4, 6..7), hit.matches)
    }

    @Test
    fun searchMessages_matchDeepInLongText_excerptKeepsMatchAndShiftsRanges() {
        val body = "x".repeat(100) + "needle" + "y".repeat(200)

        val hit = searchMessages(listOf(text(body, 1)), "needle").single()

        assertEquals("needle", hit.excerpt.substring(hit.matches.single()))
        assertTrue(hit.excerpt.startsWith("…") && hit.excerpt.endsWith("…"))
    }
}
