package org.yapyap.gui.screens.shell

import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.gui.state.RoomAccess
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class MessageActionsTest {
    private val fullAccess = RoomAccess(canWrite = true, canReact = true, canPin = true, archived = false)

    private fun text(id: MessageId = MessageId(Uuid.random()), body: String = "hi") =
        MessageDisplayItem.Text(id, AccountId("a"), Instant.fromEpochMilliseconds(0), body, emptyList())

    @Test
    fun menuActions_ofAnotherAuthor_offerNoEditOrDelete() {
        val actions =
            messageMenuActions(MessageSurface.Chat, own = false, hasText = true, access = fullAccess, pinned = false)

        assertFalse(MessageAction.Edit in actions)
        assertFalse(MessageAction.Delete in actions)
        assertTrue(MessageAction.Reply in actions && MessageAction.CopyText in actions)
    }

    @Test
    fun menuActions_ofTheOwnMessage_endWithReactEditPinDelete() {
        val actions =
            messageMenuActions(MessageSurface.Chat, own = true, hasText = true, access = fullAccess, pinned = false)

        assertEquals(
            listOf(MessageAction.AddReaction, MessageAction.Edit, MessageAction.Pin, MessageAction.Delete),
            actions.takeLastWhile { it != null },
        )
        assertEquals(1, actions.count { it == null })
    }

    @Test
    fun menuActions_withoutPinRights_haveNoPinEntry() {
        val actions = messageMenuActions(
            MessageSurface.Chat,
            own = true,
            hasText = true,
            access = fullAccess.copy(canPin = false),
            pinned = true
        )

        assertFalse(MessageAction.Pin in actions)
        assertFalse(MessageAction.Unpin in actions)
    }

    @Test
    fun menuActions_ofAPinnedMessage_offerUnpinInsteadOfPin() {
        val actions =
            messageMenuActions(MessageSurface.Chat, own = false, hasText = true, access = fullAccess, pinned = true)

        assertTrue(MessageAction.Unpin in actions)
        assertFalse(MessageAction.Pin in actions)
    }

    @Test
    fun menuActions_ofAFileOnlyMessage_haveNoCopyText() {
        val actions =
            messageMenuActions(MessageSurface.Chat, own = false, hasText = false, access = fullAccess, pinned = false)

        assertFalse(MessageAction.CopyText in actions)
    }

    @Test
    fun menuActions_inAThread_offerNoCreateThread() {
        val actions =
            messageMenuActions(MessageSurface.Thread, own = false, hasText = true, access = fullAccess, pinned = false)

        assertFalse(MessageAction.CreateThread in actions)
        assertTrue(MessageAction.Reply in actions)
    }

    @Test
    fun menuActions_ofASearchResult_areJumpAndCopyOnly() {
        assertEquals(
            listOf(MessageAction.Jump, null, MessageAction.CopyText, MessageAction.CopyId),
            messageMenuActions(MessageSurface.Search, own = true, hasText = true, access = fullAccess, pinned = false),
        )
    }

    @Test
    fun deleteIsDangerousAndEveryUnbuiltActionIsSoon() {
        assertTrue(MessageAction.Delete.danger)
        listOf(MessageAction.Edit, MessageAction.Delete).forEach { assertTrue(it.soon) }
        listOf(
            MessageAction.AddReaction, MessageAction.Pin, MessageAction.Unpin, MessageAction.Reply,
            MessageAction.CreateThread, MessageAction.CopyText, MessageAction.CopyId,
        ).forEach { assertFalse(it.soon) }
    }

    @Test
    fun toolbarActions_inTheChat_areReactReplyThreadMore() {
        assertEquals(
            listOf(MessageAction.AddReaction, MessageAction.Reply, MessageAction.CreateThread, MessageAction.More),
            messageToolbarActions(MessageSurface.Chat, fullAccess),
        )
    }

    @Test
    fun toolbarActions_inAThread_haveNoCreateThread() {
        assertEquals(
            listOf(MessageAction.AddReaction, MessageAction.Reply, MessageAction.More),
            messageToolbarActions(MessageSurface.Thread, fullAccess),
        )
    }

    @Test
    fun toolbarActions_ofASearchResult_areNone() {
        assertTrue(messageToolbarActions(MessageSurface.Search, fullAccess).isEmpty())
    }

    @Test
    fun menuActions_withoutWriteAndReact_offerOnlyCopyAndPin() {
        val actions = messageMenuActions(
            MessageSurface.Chat, own = true, hasText = true,
            access = RoomAccess(canWrite = false, canReact = false, canPin = true, archived = false), pinned = false,
        )

        assertEquals(listOf(MessageAction.CopyText, MessageAction.CopyId, null, MessageAction.Pin), actions)
    }

    @Test
    fun toolbarActions_withoutWriteAndReact_areMoreOnly() {
        assertEquals(
            listOf(MessageAction.More),
            messageToolbarActions(MessageSurface.Chat, RoomAccess.NONE_SELECTED),
        )
        assertEquals(
            listOf(MessageAction.More),
            messageToolbarActions(MessageSurface.Thread, RoomAccess.NONE_SELECTED),
        )
    }

    @Test
    fun toolbarActions_withReactOnly_haveNoReplyOrThread() {
        assertEquals(
            listOf(MessageAction.AddReaction, MessageAction.More),
            messageToolbarActions(MessageSurface.Chat, RoomAccess.NONE_SELECTED.copy(canReact = true)),
        )
    }

    @Test
    fun suggestThreadName_takesTheFirstFortyPlainCharacters() {
        val name = suggestThreadName("**bold** " + "x".repeat(100), "Thread", ReferenceNames.NONE)

        assertEquals(40, name.length)
        assertTrue(name.startsWith("bold xxx"))
    }

    @Test
    fun suggestThreadName_withoutText_usesTheFallback() {
        assertEquals("Thread", suggestThreadName("  ", "Thread", ReferenceNames.NONE))
    }

    @Test
    fun resolveQuote_prefersTheLoadedWindow() {
        val quoted = text()

        val quote = resolveQuote(quoted.messageId, mapOf(quoted.messageId to quoted), emptyMap())

        assertEquals(Quote.Found(quoted), quote)
    }

    @Test
    fun resolveQuote_usesFetchedMessagesAndMarksUnknownOnes() {
        val fetched = text()
        val unknown = MessageId(Uuid.random())

        val found = resolveQuote(fetched.messageId, emptyMap(), mapOf(fetched.messageId to fetched, unknown to null))

        assertEquals(Quote.Found(fetched), found)
        assertEquals(Quote.Missing, resolveQuote(unknown, emptyMap(), mapOf(unknown to null)))
    }

    @Test
    fun resolveQuote_ofAnIdNotFetchedYet_isLoading() {
        assertEquals(Quote.Loading, resolveQuote(MessageId(Uuid.random()), emptyMap(), emptyMap()))
    }
}
