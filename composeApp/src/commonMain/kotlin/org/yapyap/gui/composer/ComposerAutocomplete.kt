package org.yapyap.gui.composer

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/** A room member the composer can mention. */
data class MentionCandidate(val accountId: AccountId, val name: String)

/** A room the composer can reference with `#`. */
data class RoomCandidate(val roomId: RoomId, val name: String)

enum class QueryKind { MENTION, ROOM, EMOJI }

/** The trigger-plus-query run ending at the cursor: [start] is the index of the `@`, `#` or `:`. */
data class ActiveQuery(val kind: QueryKind, val start: Int, val query: String)

/** One popup entry; [insertion] is the text that replaces the typed query. */
sealed interface ComposerSuggestion {
    val insertion: String

    data class Member(val candidate: MentionCandidate) : ComposerSuggestion {
        override val insertion = "@${candidate.accountId.id} "
    }

    data object Everyone : ComposerSuggestion {
        override val insertion = "@everyone "
    }

    data class Room(val candidate: RoomCandidate) : ComposerSuggestion {
        override val insertion = "#${candidate.roomId.value} "
    }

    data class EmojiEntry(val emoji: Emoji) : ComposerSuggestion {
        override val insertion = emoji.char
    }
}

/** Result of an edit: the whole new text and where the cursor lands. */
data class ComposerEdit(val text: String, val cursor: Int)

private const val EVERYONE = "everyone"
private const val MIN_EMOJI_QUERY = 2
private const val EMOJI_SUGGESTION_LIMIT = 12

private fun isQueryChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '-' || c == '+' || c == '.'

/**
 * The `@name`, `#room` or `:short` query the cursor is inside, or null. The trigger must start the text
 * or follow whitespace (so `a@b`, URLs and `12:30` never open a popup); `:` needs [MIN_EMOJI_QUERY] chars.
 */
fun activeQuery(text: String, cursor: Int): ActiveQuery? {
    if (cursor !in 0..text.length) return null
    var i = cursor
    while (i > 0 && isQueryChar(text[i - 1])) i--
    if (i == 0) return null
    val kind = when (text[i - 1]) {
        '@' -> QueryKind.MENTION
        '#' -> QueryKind.ROOM
        ':' -> QueryKind.EMOJI
        else -> return null
    }
    val start = i - 1
    if (start > 0 && !text[start - 1].isWhitespace()) return null
    val query = text.substring(i, cursor)
    if (kind == QueryKind.EMOJI && query.length < MIN_EMOJI_QUERY) return null
    return ActiveQuery(kind, start, query)
}

/** Names starting with [query] first, then names containing it; case-insensitive, order otherwise kept. */
private fun <T> rankByName(items: List<T>, query: String, name: (T) -> String): List<T> {
    if (query.isEmpty()) return items
    val q = query.lowercase()
    val (prefix, rest) = items.partition { name(it).lowercase().startsWith(q) }
    return prefix + rest.filter { name(it).lowercase().contains(q) }
}

/** The popup entries for [active]; empty when nothing matches. */
fun suggestionsFor(
    active: ActiveQuery,
    members: List<MentionCandidate>,
    rooms: List<RoomCandidate>,
): List<ComposerSuggestion> = when (active.kind) {
    QueryKind.MENTION -> rankByName(
        members.map<MentionCandidate, ComposerSuggestion> { ComposerSuggestion.Member(it) } + ComposerSuggestion.Everyone,
        active.query,
    ) {
        when (it) {
            is ComposerSuggestion.Member -> it.candidate.name
            else -> EVERYONE
        }
    }

    QueryKind.ROOM -> rankByName(rooms, active.query) { it.name }.map { ComposerSuggestion.Room(it) }
    QueryKind.EMOJI -> EmojiData.search(active.query, EMOJI_SUGGESTION_LIMIT).map { ComposerSuggestion.EmojiEntry(it) }
}

/** Replaces the typed query (`[active.start, cursor)`) with [suggestion]; the cursor lands after the insertion. */
fun applySuggestion(text: String, cursor: Int, active: ActiveQuery, suggestion: ComposerSuggestion): ComposerEdit =
    insertText(text, active.start, cursor, suggestion.insertion)

/** Replaces `[selectionStart, selectionEnd)` with [insertion]; the cursor lands after it. */
fun insertText(text: String, selectionStart: Int, selectionEnd: Int, insertion: String): ComposerEdit {
    val from = minOf(selectionStart, selectionEnd).coerceIn(0, text.length)
    val to = maxOf(selectionStart, selectionEnd).coerceIn(0, text.length)
    return ComposerEdit(text.substring(0, from) + insertion + text.substring(to), from + insertion.length)
}
