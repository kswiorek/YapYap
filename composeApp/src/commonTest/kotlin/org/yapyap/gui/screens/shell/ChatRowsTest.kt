package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.CallChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
    fun key_olderMessageMergedIntoGroup_staysTheSame() {
        val newer = text(alice, secondsAgo = 30)
        val before = groupItems(listOf(newer)).single().key

        val after = groupItems(listOf(text(alice, secondsAgo = 60), newer)).single().key

        assertEquals(before, after)
    }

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

    private fun reply(author: AccountId, secondsAgo: Int, to: MessageId) =
        MessageDisplayItem.Text(
            MessageId(Uuid.random()), author, now - secondsAgo.seconds, "re", emptyList(), replyTo = to,
        )

    @Test
    fun replyFromTheSameAuthorWithinWindow_startsANewGroup() {
        val quoted = text(bob, secondsAgo = 30)
        val rows = groupItems(listOf(quoted, text(alice, secondsAgo = 20), reply(alice, 10, quoted.messageId)))

        assertEquals(listOf(1, 1, 1), rows.map { it.items.size })
    }

    @Test
    fun messageAfterAReply_joinsTheReplysGroup() {
        val quoted = text(bob, secondsAgo = 30)
        val rows = groupItems(listOf(quoted, reply(alice, 20, quoted.messageId), text(alice, secondsAgo = 10)))

        assertEquals(listOf(1, 2), rows.map { it.items.size })
    }

    @Test
    fun firstUnread_startsAGroupMarkedUnread() {
        val a = text(alice, secondsAgo = 30)
        val b = text(alice, secondsAgo = 20)
        val rows = groupItems(listOf(a, b), firstUnread = b.messageId)

        assertEquals(listOf(false, true), rows.map { it.startsUnread })
        assertEquals(listOf(1, 1), rows.map { it.items.size })
    }

    @Test
    fun firstUnreadId_isTheFirstMessageFromOthersAfterTheReadMark() {
        val old = text(bob, secondsAgo = 100)
        val mine = text(alice, secondsAgo = 40)
        val unread = text(bob, secondsAgo = 30)
        val readAt = (now - 50.seconds).toEpochMilliseconds()

        assertEquals(unread.messageId, firstUnreadId(listOf(old, mine, unread, text(bob, 10)), readAt, alice))
    }

    @Test
    fun firstUnreadId_withoutAReadMarkOrNewMessages_isNull() {
        val items = listOf(text(bob, secondsAgo = 100))

        assertNull(firstUnreadId(items, lastReadAtMillis = 0, localId = alice))
        assertNull(firstUnreadId(items, lastReadAtMillis = now.toEpochMilliseconds(), localId = alice))
    }

    @Test
    fun firstUnreadId_ignoresTheOwnMessages() {
        val items = listOf(text(alice, secondsAgo = 10))

        assertNull(firstUnreadId(items, (now - 60.seconds).toEpochMilliseconds(), alice))
    }

    private fun call(
        author: AccountId,
        secondsAgo: Int,
        id: MessageId = MessageId(Uuid.random()),
    ) =
        MessageDisplayItem.Call(
            messageId = id,
            accountId = author,
            timestamp = now - secondsAgo.seconds,
            device = PeerId("device-1"),
            change = CallChange.JOINED,
            boundary = true,
        )

    private fun openerLog(id: MessageId) =
        mapOf(id to CallLogSummary(duration = null, ongoing = true, missed = false))

    @Test
    fun callNodeOpeningNoCall_isDropped_andTextGroupsAcrossIt() {
        val rows = groupItems(
            listOf(text(alice, secondsAgo = 30), call(alice, 20), text(alice, secondsAgo = 10)),
        )

        assertEquals(listOf(2), rows.map { it.items.size })
    }

    @Test
    fun callOpener_isItsOwnGroup_andSurroundingTextStaysGrouped() {
        val opener = call(alice, 20)
        val rows = groupItems(
            listOf(text(alice, secondsAgo = 30), opener, text(alice, secondsAgo = 10), text(alice, secondsAgo = 5)),
            calls = openerLog(opener.messageId),
        )

        assertEquals(listOf(1, 1, 2), rows.map { it.items.size })
        assertEquals(listOf<MessageDisplayItem>(opener), rows[1].items)
        assertEquals("call:${opener.messageId}", rows[1].key)
    }

    @Test
    fun callNodeInsideACall_isDropped_andTakesNoPartInGrouping() {
        val opener = call(bob, 40)
        val join = call(alice, 25)
        val rows = groupItems(
            listOf(opener, text(alice, secondsAgo = 30), join, text(alice, secondsAgo = 10)),
            calls = openerLog(opener.messageId),
        )

        assertEquals(listOf(1, 2), rows.map { it.items.size })
    }

    @Test
    fun callOpener_afterSameAuthorText_doesNotJoinItsGroup() {
        val opener = call(alice, 20)
        val rows = groupItems(
            listOf(text(alice, secondsAgo = 30), opener),
            calls = openerLog(opener.messageId),
        )

        assertEquals(listOf(1, 1), rows.map { it.items.size })
    }
}
