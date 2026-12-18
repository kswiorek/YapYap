package org.yapyap.gui.mentions

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.withStyle
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/**
 * How the reference tokens of [MentionMatcher] read to a person. A message keeps the ids (`@<AccountId>`,
 * `#<RoomId>`); everything a person sees, previews and input fields included, shows the names instead.
 */
class ReferenceNames(
    private val accounts: Map<AccountId, String>,
    private val rooms: Map<RoomId, String>,
    private val unknownUser: String,
    private val unknownRoom: String,
) {
    /** What [token] reads as: `@name`, `@everyone` or `#room`. */
    fun label(token: MentionMatcher.Token): String = when (token) {
        is MentionMatcher.Token.Mention -> "@" + (accounts[token.accountId] ?: unknownUser)
        is MentionMatcher.Token.Everyone -> "@everyone"
        is MentionMatcher.Token.RoomRef -> "#" + (rooms[token.roomId] ?: unknownRoom)
    }

    /** [accountId]'s display name; null for an account the shell does not know. */
    fun accountName(accountId: AccountId): String? = accounts[accountId]

    /** [text] with every reference token replaced by its [label]. */
    fun resolve(text: String): String {
        val tokens = MentionMatcher.find(text)
        if (tokens.isEmpty()) return text
        val out = StringBuilder()
        var pos = 0
        for (token in tokens) {
            val range = token.range
            if (range.first < pos) continue
            out.append(text, pos, range.first).append(label(token))
            pos = range.last + 1
        }
        return out.append(text, pos, text.length).toString()
    }

    companion object {
        /** No names known: every reference reads as unknown, never as its id. */
        val NONE = ReferenceNames(emptyMap(), emptyMap(), "?", "?")
    }
}

/** The names the shell knows, for previews and input fields; outside a shell references read as unknown. */
val LocalReferenceNames = staticCompositionLocalOf { ReferenceNames.NONE }

/**
 * Shows each reference token of an input field as its name, styled with [style]. A token is one unit to
 * the cursor: every position inside it maps to its end, and a position inside its name to its nearer edge.
 */
class ReferenceTransformation(
    private val names: ReferenceNames,
    private val style: SpanStyle,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        val tokens = nonOverlapping(raw)
        if (tokens.isEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val spans = ArrayList<TokenSpan>(tokens.size)
        val shown = buildAnnotatedString {
            var pos = 0
            for (token in tokens) {
                append(raw.substring(pos, token.range.first))
                val shownStart = length
                withStyle(style) { append(names.label(token)) }
                spans += TokenSpan(token.range.first, token.range.last + 1, shownStart, length)
                pos = token.range.last + 1
            }
            append(raw.substring(pos))
        }
        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                var shift = 0
                for (span in spans) {
                    if (offset <= span.rawStart) break
                    if (offset < span.rawEnd) return span.shownEnd
                    shift = span.shownEnd - span.rawEnd
                }
                return (offset + shift).coerceIn(0, shown.length)
            }

            override fun transformedToOriginal(offset: Int): Int {
                var shift = 0
                for (span in spans) {
                    if (offset <= span.shownStart) break
                    if (offset < span.shownEnd) {
                        return if (offset - span.shownStart < span.shownEnd - offset) span.rawStart else span.rawEnd
                    }
                    shift = span.rawEnd - span.shownEnd
                }
                return (offset + shift).coerceIn(0, raw.length)
            }
        }
        return TransformedText(shown, mapping)
    }

    override fun equals(other: Any?): Boolean =
        other is ReferenceTransformation && other.names === names && other.style == style

    override fun hashCode(): Int = names.hashCode() * 31 + style.hashCode()
}

/** Where one token sits in the stored text (`raw`) and in what the field shows (`shown`); ends are exclusive. */
private class TokenSpan(val rawStart: Int, val rawEnd: Int, val shownStart: Int, val shownEnd: Int)

/**
 * Keeps the reference tokens of an edited field whole, so no part of an id ever shows: an edit that removes
 * part of a token removes the whole token, a word typed straight after a token gets a space first (it would
 * otherwise run into the id and stop it matching), and a cursor or selection edge that lands inside a token
 * moves to its edge (the far one when the cursor moved forward, so arrow keys step over it in one press).
 */
fun keepReferencesWhole(old: TextFieldValue, new: TextFieldValue): TextFieldValue {
    val oldTokens = nonOverlapping(old.text)
    if (new.text != old.text && oldTokens.isNotEmpty()) {
        val prefix = commonPrefix(old.text, new.text)
        val suffix = commonSuffix(old.text, new.text, prefix)
        val removedEnd = old.text.length - suffix
        var inserted = new.text.substring(prefix, new.text.length - suffix)
        val cut = oldTokens.filter { it.range.first < removedEnd && it.range.last + 1 > prefix }
        val from = minOf(prefix, cut.minOfOrNull { it.range.first } ?: prefix)
        val to = maxOf(removedEnd, cut.maxOfOrNull { it.range.last + 1 } ?: removedEnd)
        val runsOn = inserted.firstOrNull()?.let { it.isLetterOrDigit() || it == '_' } == true &&
                oldTokens.any { it.range.last + 1 == from }
        if (runsOn) inserted = " $inserted"
        if (from != prefix || to != removedEnd || runsOn) {
            val text = old.text.substring(0, from) + inserted + old.text.substring(to)
            return TextFieldValue(text, TextRange(from + inserted.length))
        }
    }
    val tokens = nonOverlapping(new.text)
    if (tokens.isEmpty()) return new
    val forward = new.selection.end > old.selection.end
    fun snap(offset: Int): Int {
        val inside = tokens.firstOrNull { offset > it.range.first && offset <= it.range.last } ?: return offset
        return if (forward) inside.range.last + 1 else inside.range.first
    }

    val selection = TextRange(snap(new.selection.start), snap(new.selection.end))
    return if (selection == new.selection) new else new.copy(selection = selection)
}

private fun nonOverlapping(text: String): List<MentionMatcher.Token> {
    var end = -1
    return MentionMatcher.find(text).filter { token ->
        (token.range.first > end).also { if (it) end = token.range.last }
    }
}

private fun commonPrefix(a: String, b: String): Int {
    val max = minOf(a.length, b.length)
    var i = 0
    while (i < max && a[i] == b[i]) i++
    return i
}

private fun commonSuffix(a: String, b: String, prefix: Int): Int {
    val max = minOf(a.length, b.length) - prefix
    var i = 0
    while (i < max && a[a.length - 1 - i] == b[b.length - 1 - i]) i++
    return i
}
