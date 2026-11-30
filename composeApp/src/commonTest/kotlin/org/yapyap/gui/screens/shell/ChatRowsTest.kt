package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class ChatRowsTest {

    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val now = Clock.System.now()

    private fun text(author: AccountId, secondsAgo: Int, id: MessageId = MessageId(Uuid.random())) =
        MessageDisplayItem.Text(id, author, now - secondsAgo.seconds, "hi", emptyList())

    /**
     * The crash: an orphan whose gap precedes it and which starts a new group (different
     * author). Gap and message share a message id; their row keys must still differ.
     */
    @Test
    fun orphanStartingANewGroup_hasUniqueRowKeys() {
        val orphanId = MessageId(Uuid.random())
        val orphan = text(bob, secondsAgo = 10, id = orphanId)
        val gap =
            MessageDisplayItem.Gap(orphanId, bob, orphan.timestamp, missingPrevIds = listOf(MessageId(Uuid.random())))
        val rows = groupItems(listOf(text(alice, secondsAgo = 60), gap, orphan))

        val keys = rows.map { it.key }
        assertEquals(keys.size, keys.toSet().size, "duplicate LazyColumn keys: $keys")
        assertEquals(listOf("gap:$orphanId", "grp:$orphanId"), keys.takeLast(2))
    }

    @Test
    fun sameAuthorWithinWindow_joinsOneGroup() {
        val rows = groupItems(listOf(text(alice, secondsAgo = 20), text(alice, secondsAgo = 10)))

        assertEquals(listOf(2), rows.map { it.items.size })
    }

    @Test
    fun sameAuthorAfterTheWindow_startsANewGroup() {
        val rows = groupItems(listOf(text(alice, secondsAgo = 400), text(alice, secondsAgo = 10)))

        assertEquals(listOf(1, 1), rows.map { it.items.size })
    }

    @Test
    fun otherAuthor_startsANewGroup() {
        val rows = groupItems(listOf(text(alice, secondsAgo = 20), text(bob, secondsAgo = 10)))

        assertEquals(listOf(alice, bob), rows.map { it.author })
    }

    @Test
    fun gapIsItsOwnRow_andItsMessageStartsTheNextOne() {
        val orphanId = MessageId(Uuid.random())
        val orphan = text(alice, secondsAgo = 5, id = orphanId)
        val gap =
            MessageDisplayItem.Gap(orphanId, alice, orphan.timestamp, missingPrevIds = listOf(MessageId(Uuid.random())))
        val rows = groupItems(listOf(text(alice, secondsAgo = 30), gap, orphan))

        assertEquals(3, rows.size)
        assertEquals(listOf<MessageDisplayItem>(gap), rows[1].items)
        assertEquals(listOf<MessageDisplayItem>(orphan), rows[2].items)
    }
}
