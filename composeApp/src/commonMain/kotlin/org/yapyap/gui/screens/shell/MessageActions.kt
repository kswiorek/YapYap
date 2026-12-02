package org.yapyap.gui.screens.shell

import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.protocol.MessageId

private const val THREAD_NAME_LEAD = 40

/** What a user can do with one message; the hover toolbar and the right-click menu both list these. */
sealed interface MessageAction {
    /** True while the action is announced but not built: its entry carries a `Soon` chip and only toasts. */
    val soon: Boolean get() = false

    /** Red entry in the menu. */
    val danger: Boolean get() = false

    data object AddReaction : MessageAction {
        override val soon = true
    }

    data object Reply : MessageAction
    data object CreateThread : MessageAction

    /** Toolbar only: opens the menu. */
    data object More : MessageAction
    data object CopyText : MessageAction
    data object CopyId : MessageAction

    data object Edit : MessageAction {
        override val soon = true
    }

    data object Pin : MessageAction {
        override val soon = true
    }

    data object Delete : MessageAction {
        override val soon = true
        override val danger = true
    }
}

/** The actions of the toolbar that floats over a hovered message. */
val messageToolbarActions: List<MessageAction> = listOf(
    MessageAction.AddReaction,
    MessageAction.Reply,
    MessageAction.CreateThread,
    MessageAction.More,
)

/**
 * The entries of a message's right-click menu; null is a divider. Editing and deleting are the
 * author's alone ([own]); a message without text ([hasText] false, files only) has nothing to copy.
 */
fun messageMenuActions(own: Boolean, hasText: Boolean): List<MessageAction?> = buildList {
    add(MessageAction.Reply)
    add(MessageAction.CreateThread)
    if (hasText) add(MessageAction.CopyText)
    add(MessageAction.CopyId)
    add(null)
    add(MessageAction.AddReaction)
    if (own) add(MessageAction.Edit)
    add(MessageAction.Pin)
    if (own) add(MessageAction.Delete)
}

/** The message the composer is replying to, with the name shown in its bar. */
data class ReplyTarget(val messageId: MessageId, val authorName: String)

/** A thread title suggested from a message: the start of its plain text, or [fallback] when it has none. */
fun suggestThreadName(text: String, fallback: String): String {
    val plain = quoteExcerpt(text)
    if (plain.isEmpty()) return fallback
    return plain.take(THREAD_NAME_LEAD).trimEnd()
}

/** The one-line plain text of a quoted message, for the reply preview. */
fun quoteExcerpt(text: String): String =
    DiscordMarkdownTransformer.stripToPlain(text).replace(Regex("\\s+"), " ").trim()
