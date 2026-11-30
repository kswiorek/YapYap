package org.yapyap.gui.markdown

import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_OPEN
import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

enum class InlineStyle { CODE, UNDERLINE, BOLD_ITALIC, BOLD, STRIKE, ITALIC }

/** One run of a block's text after inline parsing; [DiscordMarkdownTransformer] sentinels are consumed. */
sealed interface Inline {
    data class Plain(val text: String) : Inline
    data class Styled(val style: InlineStyle, val text: String) : Inline
    data class Spoiler(val text: String) : Inline
    data class Link(val label: String, val url: String) : Inline
    data class Mention(val accountId: AccountId) : Inline
    data object Everyone : Inline
    data class RoomRef(val roomId: RoomId) : Inline
}

/** Alternatives are ordered by specificity; code comes first so its contents are never read as markup. */
private val TOKEN = Regex(
    "`(?<code>[^`\n]+)`" +
            "|$UL_OPEN(?<underline>.+?)$UL_CLOSE" +
            "|$SP_OPEN(?<spoiler>.+?)$SP_CLOSE" +
            "|\\*\\*\\*(?<boldItalic>.+?)\\*\\*\\*" +
            "|\\*\\*(?<bold>.+?)\\*\\*" +
            "|~~(?<strike>.+?)~~" +
            "|\\[(?<label>.+?)]\\((?<labelUrl>[^)]+)\\)" +
            // A link whose embed the sender suppressed.
            "|<(?<angleUrl>https?://[^\\s<>]+)>" +
            "|(?<bareUrl>https?://[^\\s<>]+)" +
            "|(?<!\\w)\\*(?<starItalic>[^*\n]+)\\*" +
            "|(?<!\\w)_(?<underscoreItalic>[^_\n]+)_",
)

/** Parses one block's text (already through [DiscordMarkdownTransformer.transform]) into runs. */
fun parseInline(text: String): List<Inline> {
    val out = mutableListOf<Inline>()
    var pos = 0
    for (m in TOKEN.findAll(text)) {
        if (m.range.first > pos) out += plainRuns(text.substring(pos, m.range.first))
        out += tokenRun(m.groups)
        pos = m.range.last + 1
    }
    if (pos < text.length) out += plainRuns(text.substring(pos))
    return out
}

private fun tokenRun(g: MatchGroupCollection): Inline {
    fun group(name: String) = g[name]?.value
    group("code")?.let { return Inline.Styled(InlineStyle.CODE, it) }
    group("underline")?.let { return Inline.Styled(InlineStyle.UNDERLINE, it) }
    group("spoiler")?.let { return Inline.Spoiler(it) }
    group("boldItalic")?.let { return Inline.Styled(InlineStyle.BOLD_ITALIC, it) }
    group("bold")?.let { return Inline.Styled(InlineStyle.BOLD, it) }
    group("strike")?.let { return Inline.Styled(InlineStyle.STRIKE, it) }
    group("label")?.let { return Inline.Link(it, group("labelUrl").orEmpty()) }
    (group("angleUrl") ?: group("bareUrl"))?.let { return Inline.Link(it, it) }
    return Inline.Styled(InlineStyle.ITALIC, group("starItalic") ?: group("underscoreItalic").orEmpty())
}

/** Text between markup tokens: plain runs with the mention and room tokens of [MentionMatcher] lifted out. */
private fun plainRuns(text: String): List<Inline> {
    val out = mutableListOf<Inline>()
    var pos = 0
    for (token in MentionMatcher.find(text)) {
        val range = when (token) {
            is MentionMatcher.Token.Mention -> token.range
            is MentionMatcher.Token.Everyone -> token.range
            is MentionMatcher.Token.RoomRef -> token.range
        }
        if (range.first > pos) out += Inline.Plain(text.substring(pos, range.first))
        out += when (token) {
            is MentionMatcher.Token.Mention -> Inline.Mention(token.accountId)
            is MentionMatcher.Token.Everyone -> Inline.Everyone
            is MentionMatcher.Token.RoomRef -> Inline.RoomRef(token.roomId)
        }
        pos = range.last + 1
    }
    if (pos < text.length) out += Inline.Plain(text.substring(pos))
    return out
}
