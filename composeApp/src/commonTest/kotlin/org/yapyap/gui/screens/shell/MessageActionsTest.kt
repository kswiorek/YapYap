package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class MessageActionsTest {
    private fun text(id: MessageId = MessageId(Uuid.random()), body: String = "hi") =
        MessageDisplayItem.Text(id, AccountId("a"), Instant.fromEpochMilliseconds(0), body, emptyList())

    @Test
    fun menuActions_ofAnotherAuthor_offerNoEditOrDelete() {
        val actions = messageMenuActions(own = false, hasText = true)

        assertFalse(MessageAction.Edit in actions)
        assertFalse(MessageAction.Delete in actions)
        assertTrue(MessageAction.Reply in actions && MessageAction.CopyText in actions)
    }

    @Test
    fun menuActions_ofTheOwnMessage_endWithEditPinDelete() {
        val actions = messageMenuActions(own = true, hasText = true)

        assertEquals(
            listOf(MessageAction.AddReaction, MessageAction.Edit, MessageAction.Pin, MessageAction.Delete),
            actions.takeLastWhile { it != null },
        )
        assertEquals(1, actions.count { it == null })
    }

    @Test
    fun menuActions_ofAFileOnlyMessage_haveNoCopyText() {
        assertFalse(MessageAction.CopyText in messageMenuActions(own = false, hasText = false))
    }

    @Test
    fun deleteIsDangerousAndEveryUnbuiltActionIsSoon() {
        assertTrue(MessageAction.Delete.danger)
        listOf(MessageAction.AddReaction, MessageAction.Edit, MessageAction.Pin, MessageAction.Delete)
            .forEach { assertTrue(it.soon) }
        listOf(MessageAction.Reply, MessageAction.CreateThread, MessageAction.CopyText, MessageAction.CopyId)
            .forEach { assertFalse(it.soon) }
    }

    @Test
    fun toolbarActions_areReactReplyThreadMore() {
        assertEquals(
            listOf(MessageAction.AddReaction, MessageAction.Reply, MessageAction.CreateThread, MessageAction.More),
            messageToolbarActions,
        )
    }

    @Test
    fun suggestThreadName_takesTheFirstFortyPlainCharacters() {
        val name = suggestThreadName("**bold** " + "x".repeat(100), "Thread")

        assertEquals(40, name.length)
        assertTrue(name.startsWith("bold xxx"))
    }

    @Test
    fun suggestThreadName_withoutText_usesTheFallback() {
        assertEquals("Thread", suggestThreadName("  ", "Thread"))
    }

    @Test
    fun resolveQuote_prefersTheLoadedWindow() {
        val quoted = text()

        val quote = resolveQuote(quoted.messageId, mapOf(quoted.messageId to quoted), emptyMap())

        assertEquals(Quote.Found(quoted, loadedInChat = true), quote)
    }

    @Test
    fun resolveQuote_usesFetchedMessagesAndMarksUnknownOnes() {
        val fetched = text()
        val unknown = MessageId(Uuid.random())

        val found = resolveQuote(fetched.messageId, emptyMap(), mapOf(fetched.messageId to fetched, unknown to null))

        assertEquals(Quote.Found(fetched, loadedInChat = false), found)
        assertEquals(Quote.Missing, resolveQuote(unknown, emptyMap(), mapOf(unknown to null)))
    }

    @Test
    fun resolveQuote_ofAnIdNotFetchedYet_isLoading() {
        assertEquals(Quote.Loading, resolveQuote(MessageId(Uuid.random()), emptyMap(), emptyMap()))
    }
}
