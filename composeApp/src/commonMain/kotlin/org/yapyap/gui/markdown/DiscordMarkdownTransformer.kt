package org.yapyap.gui.markdown

import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.gui.mentions.ReferenceNames

/**
 * The Discord dialect layer (docs/history/gui/07-implementation-plan.md §5) in front of the markdown
 * library's CommonMark/GFM parser. It turns a message into markdown the library reads the way
 * Discord would:
 *
 * - **Code first.** Code blocks follow Discord's rule (three backticks anywhere, on one line or
 *   many, an optional language word on the first line) and come out as canonical fences on their
 *   own lines. Code blocks and spans are masked, so nothing below touches them.
 * - **CommonMark-only syntax is escaped** so it shows as typed: images, raw HTML, setext headings
 *   and thematic breaks, `####`+ headings, indented code, tables, reference definitions, `+` and
 *   `1)` lists, and `>` without a space.
 * - **Discord-only syntax becomes sentinels** in the Unicode private-use area, which the parser
 *   reads as plain text and [withDiscordSpans] turns into styles after parsing: underline
 *   ([UL_OPEN]..[UL_CLOSE]), spoilers ([SP_OPEN]..[SP_CLOSE]) and tokens ([TOKEN_OPEN] payload
 *   [TOKEN_CLOSE]) for mentions, room references and timestamps. `>>>` quotes to the end and
 *   `-#` subtext becomes a level-6 heading.
 *
 * Private-use characters a user typed are dropped first, so a message cannot forge a sentinel.
 * Pure Kotlin, no dependencies.
 */
object DiscordMarkdownTransformer {
    const val UL_OPEN = ''
    const val UL_CLOSE = ''
    const val SP_OPEN = ''
    const val SP_CLOSE = ''
    const val TOKEN_OPEN = ''
    const val TOKEN_CLOSE = ''

    /** Token payloads: `u:<account hex>`, `e` (@everyone), `r:<room uuid>`, `t:<unix seconds>:<style>`. */
    const val TOKEN_USER = "u:"
    const val TOKEN_EVERYONE = "e"
    const val TOKEN_ROOM = "r:"
    const val TOKEN_TIME = "t:"

    private const val MASK = ''
    private const val TRIPLE_TICK = "```"
    private const val NBSP = ' '

    private val CODE_BLOCK = Regex("$TRIPLE_TICK([\\s\\S]*?)$TRIPLE_TICK")
    private val CODE_SPAN = Regex("``[^\n]+?``|`[^`\n]+`")
    private val LANGUAGE = Regex("^[A-Za-z0-9_+#.-]{1,32}$")
    private val TIMESTAMP = Regex("<t:(-?\\d{1,13})(?::([tTdDfFR]))?>")
    private val UNDERLINE = Regex("__(.+?)__")
    private val SPOILER = Regex("\\|\\|(.+?)\\|\\|")

    /** `<` that would open raw HTML; `<https://…>` stays an autolink (Discord's embed suppression). */
    private val HTML_OPEN = Regex("<(?=[A-Za-z/!?])(?!https?://)")
    private val DEEP_HEADING = Regex("^#{4,}(\\s|$)")
    private val RULE_OR_SETEXT = Regex("^(?:=+|(?:-[ \\t]*){2,}|(?:\\*[ \\t]*){3,}|(?:_[ \\t]*){3,})$")
    private val REFERENCE_DEFINITION = Regex("^\\[[^\\]]+]:")
    private val TABLE_DELIMITER = Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
    private val LIST_ITEM = Regex("^(?:[-*]|\\d+\\.)\\s")
    private val PAREN_LIST = Regex("^(\\d+)\\)\\s")

    private val PLAIN_REWRITES = listOf(
        Regex("```(?:[A-Za-z0-9_+#.-]{1,32}\\n)?([\\s\\S]*?)```") to "$1",
        Regex("`([^`]*)`") to "$1",
        Regex("\\*\\*\\*(.+?)\\*\\*\\*") to "$1",
        Regex("\\*\\*(.+?)\\*\\*") to "$1",
        UNDERLINE to "$1",
        Regex("~~(.+?)~~") to "$1",
        Regex("(^|\\W)\\*(.+?)\\*") to "$1$2",
        Regex("(^|\\W)_([^_]+)_") to "$1$2",
        SPOILER to "$1",
        Regex("\\[(.+?)]\\([^)]+\\)") to "$1",
        Regex("^#{1,3}\\s", RegexOption.MULTILINE) to "",
        Regex("^-#\\s?", RegexOption.MULTILINE) to "",
        Regex("^>{1,3}\\s?", RegexOption.MULTILINE) to "",
    )

    fun transform(input: String): String {
        if (input.isEmpty()) return input
        // Anti-forgery: no sentinel or mask character survives from the input.
        var text = input.filter { c -> c !in ''..'' }
        val masked = mutableListOf<String>()
        fun mask(code: String): String {
            masked += code
            return "$MASK${masked.size - 1}$MASK"
        }
        text = CODE_BLOCK.replace(text) { m ->
            val before = if (m.range.first == 0 || text[m.range.first - 1] == '\n') "" else "\n"
            val after = if (m.range.last == text.lastIndex || text[m.range.last + 1] == '\n') "" else "\n"
            before + mask(canonicalFence(m.groupValues[1])) + after
        }
        text = CODE_SPAN.replace(text) { m -> mask(m.value) }
        text = TIMESTAMP.replace(text) { m ->
            "$TOKEN_OPEN$TOKEN_TIME${m.groupValues[1]}:${m.groupValues[2].ifEmpty { "f" }}$TOKEN_CLOSE"
        }
        text = quoteToEnd(text)
        text = text.lines().joinToString("\n") { neutralize(it) }
        text = subtext(text)
        text = UNDERLINE.replace(text) { m -> "$UL_OPEN${m.groupValues[1]}$UL_CLOSE" }
        text = SPOILER.replace(text) { m -> "$SP_OPEN${m.groupValues[1]}$SP_CLOSE" }
        text = mentions(text)
        masked.forEachIndexed { i, code -> text = text.replace("$MASK$i$MASK", code) }
        return text
    }

    /**
     * A Discord code block as a CommonMark fence: the first line is the language when it is one
     * word and more lines follow; one leading and one trailing newline belong to the fence.
     */
    private fun canonicalFence(body: String): String {
        val firstBreak = body.indexOf('\n')
        val first = if (firstBreak < 0) "" else body.substring(0, firstBreak)
        val (language, code) = if (firstBreak >= 0 && LANGUAGE.matches(first.trim())) {
            first.trim() to body.substring(firstBreak + 1)
        } else {
            "" to body.removePrefix("\n")
        }
        return "$TRIPLE_TICK$language\n${code.removeSuffix("\n")}\n$TRIPLE_TICK"
    }

    /** Escapes what CommonMark would read as structure Discord does not have; see the class doc. */
    private fun neutralize(line: String): String {
        val trimmed = line.trimStart()
        if (trimmed.isEmpty()) return line
        val indent = line.substring(0, line.length - trimmed.length)
        var body = trimmed
        when {
            DEEP_HEADING.containsMatchIn(body) -> body = "\\$body"
            RULE_OR_SETEXT.matches(body) -> body = "\\$body"
            REFERENCE_DEFINITION.containsMatchIn(body) -> body = "\\$body"
            body.startsWith("+ ") -> body = "\\$body"
            body.startsWith(">") && !body.startsWith("> ") && body != ">" -> body = "\\$body"
        }
        PAREN_LIST.find(body)?.let { m -> body = "${m.groupValues[1]}\\${body.substring(m.groupValues[1].length)}" }
        if ('|' in body && TABLE_DELIMITER.matches(body)) body = body.replaceFirst("|", "\\|")
        body = body.replace("![", "\\![")
        body = HTML_OPEN.replace(body, "\\\\<")
        // Four spaces of indent would be an indented code block; Discord keeps them as text.
        val columns = indent.sumOf { if (it == '\t') 4 else 1 }
        val keptIndent =
            if (columns >= 4 && !LIST_ITEM.containsMatchIn(body)) NBSP.toString().repeat(columns) else indent
        return keptIndent + body
    }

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

    /** `-# text` → the level-6 heading the renderer draws as subtext. */
    internal fun subtext(text: String): String =
        text.lines().joinToString("\n") { line ->
            val t = line.trimStart()
            if (t.startsWith("-# ") || t == "-#") "###### " + t.removePrefix("-#").trimStart() else line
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

    /** Strip all Discord formatting to plain text. References keep their ids: use the overload for anything shown. */
    fun stripToPlain(text: String): String =
        PLAIN_REWRITES.fold(text) { out, (regex, replacement) -> regex.replace(out, replacement) }.trim()

    /** [text] as a person reads it in one plain line or snippet: no formatting, references by name. */
    fun stripToPlain(text: String, references: ReferenceNames): String = references.resolve(stripToPlain(text))
}
