package org.yapyap.gui.markdown

import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.gui.mentions.ReferenceNames

/**
 * The Discord dialect layer in front of the markdown library's CommonMark/GFM parser. It turns a message into
 * markdown the library reads the way Discord would:
 *
 * - **What is literal comes first.** Code blocks, code spans, backslash escapes and web addresses are masked in one
 *   pass, so nothing below touches them. A code block follows Discord's rule (three backticks anywhere, on one line or
 *   many, an optional language word on the first line) and comes out as a fence on its own lines, inside the quote it
 *   was written in.
 * - **CommonMark-only syntax is escaped** so it shows as typed: images, raw HTML, setext headings and thematic breaks,
 *   `####`+ headings, indented code, `~~~` and unclosed fences, tables, reference definitions, `+` and `1)` lists, `>`
 *   without a space, quotes in a quote, and links that open nothing (only web and mail addresses do).
 * - **Lines keep Discord's meaning**: a quote or list ends at the first plain line after it, and blank lines between
 *   plain lines stay ([BLANK_LINE]).
 * - **Discord-only syntax becomes sentinels** in the Unicode private-use area, which the parser reads as plain text and
 *   [withDiscordSpans] turns into styles after parsing: underline ([UL_OPEN]..[UL_CLOSE]), spoilers ([SP_OPEN] number
 *   [SP_NUMBER_END]..[SP_CLOSE]) and tokens ([TOKEN_OPEN] payload [TOKEN_CLOSE]) for mentions, room references and
 *   timestamps. An underline or spoiler over several lines is marked on each of them, since the parser may put them in
 *   different blocks; the pieces of one spoiler share its number. A spoiler around a code block is marked in the
 *   fence's info string ([fenceInfo]). `>>>` quotes to the end and `-#` subtext becomes a level-6 heading.
 *
 * Private-use characters a user typed are dropped first, so a message cannot forge a sentinel.
 * Pure Kotlin, no dependencies.
 */
object DiscordMarkdownTransformer {
    const val UL_OPEN = '\uE000'
    const val UL_CLOSE = '\uE001'
    const val SP_OPEN = '\uE002'
    const val SP_CLOSE = '\uE003'
    const val TOKEN_OPEN = '\uE004'
    const val TOKEN_CLOSE = '\uE005'
    const val SP_NUMBER_END = '\uE006'

    /** Stands on a blank line inside a paragraph, which would otherwise end there. */
    const val BLANK_LINE = '\uE007'

    /** Every character that may be a sentinel; none survives from what a user typed. */
    val SENTINELS = '\uE000'..'\uE0FF'

    /** Token payloads: `u:<account hex>`, `e` (@everyone), `r:<room uuid>`, `t:<unix seconds>:<style>`. */
    const val TOKEN_USER = "u:"
    const val TOKEN_EVERYONE = "e"
    const val TOKEN_ROOM = "r:"
    const val TOKEN_TIME = "t:"

    private const val MASK = '\uE00F'
    private const val FENCE_MASK = '\uE00E'
    private const val TRIPLE_TICK = "```"
    private const val NBSP = '\u00A0'

    /** What stands as typed, by group: a code block's body, a code span, an escape, a web address. */
    private val LITERAL = Regex(
        "$TRIPLE_TICK([\\s\\S]+?)$TRIPLE_TICK" +
            "|((?<!`)``(?!`)[^\n]+?(?<!`)``(?!`)|`[^`\n]+`)" +
            "|(\\\\[^\\sA-Za-z0-9])" +
            "|(https?://(?:(?!\\|\\|)[^\\s<>`])+)",
    )
    private val MASKED = Regex("$MASK(\\d+)$MASK")
    private val MASKED_FENCE = Regex("(?:$SP_OPEN(\\d+)$SP_NUMBER_END)?$FENCE_MASK(\\d+)$FENCE_MASK$SP_CLOSE?")
    private val FENCE_SPOILER = Regex("^([^$SP_OPEN]*)$SP_OPEN(\\d+)$SP_NUMBER_END$")

    /** Closing punctuation and formatting around a web address that is not part of it. */
    private const val AFTER_URL = "_*~|).,;:!?\"'"

    /** What may stand before a code block on its line without moving the block to a line of its own. */
    private val FENCE_CONTAINER = Regex("^(?:>>> |(?:> )*)[ \\t]*$")
    private val QUOTE_MARKS = Regex("^(?:> )+")
    private val LANGUAGE = Regex("^[A-Za-z0-9_+#.-]{1,32}$")
    private val TIMESTAMP = Regex("<t:(-?\\d{1,13})(?::([tTdDfFR]))?>")
    private val UNDERLINE = Regex("__([\\s\\S]+?)__(?!_)")
    private val SPOILER = Regex("\\|\\|([\\s\\S]+?)\\|\\|")

    /** `<` that would open raw HTML; `<https://…>` stays an autolink (Discord's embed suppression). */
    private val HTML_OPEN = Regex("<(?=[A-Za-z/!?])")
    private val DEAD_LINK = Regex("\\[(?=[^\\]\n]*]\\((?!<?$MASK|mailto:))")
    private val HEADING = Regex("^(?:#{1,3}|-#)(?:\\s|$)")
    private val DEEP_HEADING = Regex("^#{4,}(\\s|$)")
    private val RULE_OR_SETEXT = Regex("^(?:=+|(?:-[ \\t]*){2,}|(?:\\*[ \\t]*){3,}|(?:_[ \\t]*){3,})$")
    private val REFERENCE_DEFINITION = Regex("^\\[[^\\]]+]:")
    private val TABLE_DELIMITER = Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
    private val LIST_ITEM = Regex("^(?:[-*]|\\d+\\.)\\s")
    private val PAREN_LIST = Regex("^(\\d+)\\)\\s")

    /** The block markers at the start of a line, which an inline span must leave in front of it. */
    private val LINE_MARKERS = Regex("^\\s*(?:> )*\\s*(?:[-*]\\s+|\\d+\\.\\s+|#{1,6}\\s+)?")

    private val PLAIN_REWRITES = listOf(
        Regex("```(?:[A-Za-z0-9_+#.-]{1,32}\\n)?([\\s\\S]*?)```") to "$1",
        Regex("`([^`]*)`") to "$1",
        Regex("\\*\\*\\*([\\s\\S]+?)\\*\\*\\*") to "$1",
        Regex("\\*\\*([\\s\\S]+?)\\*\\*") to "$1",
        UNDERLINE to "$1",
        Regex("~~(.+?)~~") to "$1",
        Regex("(^|\\W)\\*(?!\\s)(.+?)(?<!\\s)\\*") to "$1$2",
        Regex("(^|\\W)_([^_]+)_") to "$1$2",
        SPOILER to "$1",
        Regex("\\[(.+?)]\\([^)]+\\)") to "$1",
        Regex("^#{1,3}\\s", RegexOption.MULTILINE) to "",
        Regex("^-#\\s?", RegexOption.MULTILINE) to "",
        Regex("^>{1,3}\\s?", RegexOption.MULTILINE) to "",
    )

    fun transform(input: String): String {
        if (input.isEmpty()) return input
        val literals = mutableListOf<String>()
        val fences = mutableListOf<Fence>()
        var text = maskLiterals(input.filter { it !in SENTINELS }, literals, fences)
        text = text.replace(TRIPLE_TICK, "\\`\\`\\`")
        text = TIMESTAMP.replace(text) { m ->
            "$TOKEN_OPEN$TOKEN_TIME${m.groupValues[1]}:${m.groupValues[2].ifEmpty { "f" }}$TOKEN_CLOSE"
        }
        text = quoteToEnd(text)
        text = blocks(text.lines(), quoted = false).joinToString("\n")
        text = UNDERLINE.replace(text) { m ->
            markLines(m.groupValues[1]) { if (FENCE_MASK in it) it else "$UL_OPEN$it$UL_CLOSE" }
        }
        var spoilers = 0
        text = SPOILER.replace(text) { m ->
            val number = spoilers++
            markLines(m.groupValues[1]) { "$SP_OPEN$number$SP_NUMBER_END$it$SP_CLOSE" }
        }
        text = mentions(text)
        text = text.lines().joinToString("\n") { restoreFence(it, fences) }
        return MASKED.replace(text) { m -> literals[m.groupValues[1].toInt()] }
    }

    /** The language of a fence's info string and the number of the spoiler the code block is in, each null when absent. */
    fun fenceInfo(info: String?): Pair<String?, Int?> {
        val spoiler = info?.let(FENCE_SPOILER::find) ?: return info to null
        return spoiler.groupValues[1].ifEmpty { null } to spoiler.groupValues[2].toInt()
    }

    private class Fence(val language: String, val code: List<String>)

    private fun maskLiterals(text: String, literals: MutableList<String>, fences: MutableList<Fence>): String {
        fun mask(literal: String): String {
            literals += literal
            return "$MASK${literals.size - 1}$MASK"
        }
        return LITERAL.replace(text) { m ->
            when {
                m.groups[1] != null -> {
                    val before = text.substring(text.lastIndexOf('\n', m.range.first - 1) + 1, m.range.first)
                    val after = text.substring(m.range.last + 1).substringBefore('\n')
                    val fits = FENCE_CONTAINER.matches(before)
                    val quote = QUOTE_MARKS.find(before)?.value.orEmpty()
                    fences += fenceOf(m.groupValues[1], quote.isNotEmpty(), before.length.takeIf { before.isBlank() } ?: 0)
                    val masked = "$FENCE_MASK${fences.size - 1}$FENCE_MASK"
                    (if (fits) "" else "\n$quote") + masked + (if (after.isBlank()) "" else "\n$quote")
                }

                m.groups[4] != null -> m.value.trimEnd { it in AFTER_URL }.let { mask(it) + m.value.substring(it.length) }
                else -> mask(m.value)
            }
        }
    }

    /**
     * A Discord code block: the first line is the language when it is one word and more lines follow; one leading and
     * one trailing newline belong to the fence. The marks of the quote around it, and [indent] of the line it opens on,
     * are not part of the code.
     */
    private fun fenceOf(body: String, quoted: Boolean, indent: Int): Fence {
        val lines = body.lines()
        val language = lines.first().trim().takeIf { lines.size > 1 && LANGUAGE.matches(it) }
        val code = lines.drop(1).map { line ->
            val inner = if (quoted) line.removePrefix(">").removePrefix(" ") else line
            inner.drop(inner.takeWhile { it == ' ' }.length.coerceAtMost(indent))
        }
        val firstLine = if (language != null || lines.size > 1 && lines.first().isBlank()) emptyList() else listOf(lines.first())
        val all = firstLine + code
        return Fence(language.orEmpty(), if (all.size > 1 && all.last().isBlank()) all.dropLast(1) else all)
    }

    /** [line] with its masked code block written out, every line behind the marks the block stands after. */
    private fun restoreFence(line: String, fences: List<Fence>): String {
        val masked = MASKED_FENCE.find(line) ?: return line
        val marks = line.substring(0, masked.range.first)
        val fence = fences[masked.groupValues[2].toInt()]
        val spoiler = masked.groupValues[1].let { if (it.isEmpty()) "" else "$SP_OPEN$it$SP_NUMBER_END" }
        return (listOf("$TRIPLE_TICK${fence.language}$spoiler") + fence.code + TRIPLE_TICK).joinToString("\n") { marks + it }
    }

    private enum class LineKind { TEXT, LIST, BLANK, OTHER }

    /**
     * [lines] as blocks CommonMark reads the way Discord does: every line [neutralize]d, a quote or list closed by a
     * blank line before the plain text after it, and blank lines within plain text kept as [BLANK_LINE]. A quote's
     * lines are blocks of their own ([quoted]).
     */
    private fun blocks(lines: List<String>, quoted: Boolean): List<String> {
        val out = mutableListOf<String>()
        var previous = LineKind.OTHER
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (!quoted && isQuote(line)) {
                val quote = lines.drop(i).takeWhile(::isQuote)
                blocks(quote.map { it.removePrefix(">").removePrefix(" ") }, quoted = true).mapTo(out) { "> $it" }
                i += quote.size
                if (i < lines.size && lines[i].isNotBlank()) out += ""
                previous = LineKind.OTHER
                continue
            }
            val kind = kindOf(line, previous)
            if (kind == LineKind.BLANK) {
                val next = lines.drop(i).firstOrNull { it.isNotBlank() }
                val inText = previous == LineKind.TEXT && next != null && (quoted || !isQuote(next)) &&
                    kindOf(next, previous) == LineKind.TEXT
                out += if (inText) BLANK_LINE.toString() else ""
                // The kind before the blank lines still decides for the ones that follow, except after a list.
                if (previous == LineKind.LIST) previous = LineKind.OTHER
            } else {
                val leavesList = previous == LineKind.LIST && kind == LineKind.TEXT
                // CommonMark lets only a list from 1 start right under a line of text.
                val startsList = previous == LineKind.TEXT && kind == LineKind.LIST
                if ((leavesList || startsList) && out.last().isNotEmpty()) out += ""
                out += neutralize(line)
                previous = kind
            }
            i++
        }
        return out
    }

    private fun isQuote(line: String): Boolean = line.startsWith("> ") || line == ">"

    private fun kindOf(line: String, previous: LineKind): LineKind {
        val body = line.trimStart()
        return when {
            body.isEmpty() -> LineKind.BLANK
            FENCE_MASK in body || HEADING.containsMatchIn(body) -> LineKind.OTHER
            LIST_ITEM.containsMatchIn(body) && !RULE_OR_SETEXT.matches(body) -> LineKind.LIST
            // An indented line under a list item goes on with it.
            previous == LineKind.LIST && body.length < line.length -> LineKind.LIST
            else -> LineKind.TEXT
        }
    }

    /** Escapes what CommonMark would read as structure Discord does not have; see the class doc. */
    private fun neutralize(line: String): String {
        val trimmed = line.trimStart()
        val indent = line.substring(0, line.length - trimmed.length)
        // A fence may stand behind at most three spaces, which still keeps it in a list item.
        if (FENCE_MASK in trimmed) return indent.take(3) + trimmed
        if (trimmed == "-#" || trimmed.startsWith("-# ")) return "###### " + inline(trimmed.removePrefix("-#").trimStart())
        var body = trimmed
        when {
            DEEP_HEADING.containsMatchIn(body) || RULE_OR_SETEXT.matches(body) ||
                REFERENCE_DEFINITION.containsMatchIn(body) || body.startsWith("+ ") || body.startsWith(">") ||
                body.startsWith("~~~") -> body = "\\$body"
        }
        PAREN_LIST.find(body)?.let { m -> body = "${m.groupValues[1]}\\${body.substring(m.groupValues[1].length)}" }
        if ('|' in body && TABLE_DELIMITER.matches(body)) body = body.replaceFirst("|", "\\|")
        // Four spaces of indent would be an indented code block; Discord keeps them as text.
        val columns = indent.sumOf { if (it == '\t') 4 else 1 }
        val keptIndent =
            if (columns >= 4 && !LIST_ITEM.containsMatchIn(body)) NBSP.toString().repeat(columns) else indent
        return keptIndent + inline(body)
    }

    private fun inline(body: String): String =
        DEAD_LINK.replace(HTML_OPEN.replace(body.replace("![", "\\!["), "\\\\<"), "\\\\[")

    /** [content] of a span with each non-blank line [mark]ed behind its block markers; the first goes on mid-line. */
    private fun markLines(content: String, mark: (String) -> String): String =
        content.lines().mapIndexed { index, line ->
            val markers = if (index == 0) "" else LINE_MARKERS.find(line)?.value.orEmpty()
            val rest = line.substring(markers.length)
            if (rest.isBlank() || rest == BLANK_LINE.toString()) line else markers + mark(rest)
        }.joinToString("\n")

    /** `>>> rest of message` → every line quoted. */
    internal fun quoteToEnd(text: String): String {
        val lines = text.lines()
        val idx = lines.indexOfFirst { it.startsWith(">>>") }
        if (idx < 0) return text
        val head = lines.subList(0, idx)
        val tail = lines.subList(idx, lines.size).map { line ->
            val stripped = if (line.startsWith(">>>")) line.removePrefix(">>>").trimStart() else line
            if (stripped.startsWith("> ")) stripped else "> $stripped"
        }
        return (head + tail).joinToString("\n")
    }

    /** Mention, @everyone and room tokens of [MentionMatcher] as token sentinels. */
    private fun mentions(text: String): String {
        val tokens = MentionMatcher.find(text)
        if (tokens.isEmpty()) return text
        val out = StringBuilder()
        var pos = 0
        for (token in tokens) {
            val (range, payload) = when (token) {
                is MentionMatcher.Token.Mention -> token.range to TOKEN_USER + token.accountId.id
                is MentionMatcher.Token.Everyone -> token.range to TOKEN_EVERYONE
                is MentionMatcher.Token.RoomRef -> token.range to TOKEN_ROOM + token.roomId.value
            }
            if (range.first < pos) continue
            out.append(text, pos, range.first).append(TOKEN_OPEN).append(payload).append(TOKEN_CLOSE)
            pos = range.last + 1
        }
        return out.append(text, pos, text.length).toString()
    }

    /** Whether the chat draws [text] otherwise than as typed; a mention alone doesn't count, the composer shows its name. */
    fun hasFormatting(text: String): Boolean = stripToPlain(text) != text.trim() || TIMESTAMP.containsMatchIn(text) ||
        text.lineSequence().any { LIST_ITEM.containsMatchIn(it.trimStart()) }

    /** Strip all Discord formatting to plain text. References keep their ids: use the overload for anything shown. */
    fun stripToPlain(text: String): String =
        PLAIN_REWRITES.fold(text) { out, (regex, replacement) -> regex.replace(out, replacement) }.trim()

    /** [text] as a person reads it in one plain line or snippet: no formatting, references by name. */
    fun stripToPlain(text: String, references: ReferenceNames): String = references.resolve(stripToPlain(text))
}
