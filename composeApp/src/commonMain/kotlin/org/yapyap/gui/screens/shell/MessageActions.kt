package org.yapyap.gui.screens.shell

import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.protocol.MessageId

private const val THREAD_NAME_LEAD = 40

/** Where a message is drawn; the surface decides which actions it offers and what a click on it does. */
enum class MessageSurface {
    /** The room's main chat. */
    Chat,

    /** An open thread: like the chat, but threads are one level deep, so nothing starts or shows a thread. */
    Thread,

    /** A search result: read-only, a click opens the message in its place. */
    Search,
}

/** What a user can do with one message; the hover toolbar and the right-click menu both list these. */
sealed interface MessageAction {
    /** True while the action is announced but not built: its entry carries a `Soon` chip and only toasts. */
    val soon: Boolean get() = false

    /** Red entry in the menu. */
    val danger: Boolean get() = false

    data object AddReaction : MessageAction

    data object Reply : MessageAction
    data object CreateThread : MessageAction

    /** Toolbar only: opens the menu. */
    data object More : MessageAction
    data object CopyText : MessageAction
    data object CopyId : MessageAction

    /** Search results only: shows the message in its chat or thread. */
    data object Jump : MessageAction

    data object Edit : MessageAction {
        override val soon = true
    }

    data object Pin : MessageAction

    data object Unpin : MessageAction

    data object Delete : MessageAction {
        override val soon = true
        override val danger = true
    }
}

/** The actions of the toolbar that floats over a hovered message on [surface]; a search result has none. */
fun messageToolbarActions(surface: MessageSurface): List<MessageAction> = when (surface) {
    MessageSurface.Chat -> listOf(
        MessageAction.AddReaction, MessageAction.Reply, MessageAction.CreateThread, MessageAction.More,
    )

    MessageSurface.Thread -> listOf(MessageAction.AddReaction, MessageAction.Reply, MessageAction.More)
    MessageSurface.Search -> emptyList()
}

/**
 * The entries of a message's right-click menu on [surface]; null is a divider. Editing and deleting are
 * the author's alone ([own]); a message without text ([hasText] false, files only) has nothing to copy.
 * Pinning is offered only to who [canPin], and reads as unpinning while the message is [pinned].
 */
fun messageMenuActions(
    surface: MessageSurface,
    own: Boolean,
    hasText: Boolean,
    canPin: Boolean,
    pinned: Boolean,
): List<MessageAction?> = buildList {
    if (surface == MessageSurface.Search) {
        add(MessageAction.Jump)
        add(null)
        if (hasText) add(MessageAction.CopyText)
        add(MessageAction.CopyId)
        return@buildList
    }
    add(MessageAction.Reply)
    if (surface == MessageSurface.Chat) add(MessageAction.CreateThread)
    if (hasText) add(MessageAction.CopyText)
    add(MessageAction.CopyId)
    add(null)
    add(MessageAction.AddReaction)
    if (own) add(MessageAction.Edit)
    if (canPin) add(if (pinned) MessageAction.Unpin else MessageAction.Pin)
    if (own) add(MessageAction.Delete)
}

/** The message the composer is replying to, with the name shown in its bar. */
data class ReplyTarget(val messageId: MessageId, val authorName: String)

/** A thread title suggested from a message: the start of its plain text, or [fallback] when it has none. */
fun suggestThreadName(text: String, fallback: String, references: ReferenceNames): String {
    val plain = quoteExcerpt(text, references)
    if (plain.isEmpty()) return fallback
    return plain.take(THREAD_NAME_LEAD).trimEnd()
}

/** The one-line plain text of a quoted message, references by name, for the reply preview. */
fun quoteExcerpt(text: String, references: ReferenceNames): String =
    DiscordMarkdownTransformer.stripToPlain(text, references).replace(Regex("\\s+"), " ").trim()
