package org.yapyap.gui.screens.shell

import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem

private const val EXCERPT_LEAD = 40
private const val EXCERPT_MAX = 160
private const val ELLIPSIS = "…"

/** One message matching a search: the original [item], and the [excerpt] of its plain text with the [matches] in it. */
data class SearchHit(
    val item: MessageDisplayItem.Text,
    val excerpt: String,
    val matches: List<IntRange>,
)

/**
 * Case-insensitive search over the plain text of the loaded [items] (formatting stripped), newest
 * first. A blank [query] matches nothing. Only text messages can match; history gaps never do.
 */
fun searchMessages(items: List<MessageDisplayItem>, query: String): List<SearchHit> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return items.asSequence()
        .filterIsInstance<MessageDisplayItem.Text>()
        .mapNotNull { item -> hitFor(item, needle) }
        .sortedByDescending { it.item.timestamp }
        .toList()
}

private fun hitFor(item: MessageDisplayItem.Text, needle: String): SearchHit? {
    val plain = DiscordMarkdownTransformer.stripToPlain(item.text)
    val first = plain.indexOf(needle, ignoreCase = true)
    if (first < 0) return null
    val from = if (first > EXCERPT_LEAD) first - EXCERPT_LEAD else 0
    val to = minOf(plain.length, from + EXCERPT_MAX)
    val lead = if (from > 0) ELLIPSIS else ""
    val tail = if (to < plain.length) ELLIPSIS else ""
    val shift = lead.length
    val matches = matchRanges(plain.substring(from, to), needle).map { (it.first + shift)..(it.last + shift) }
    return SearchHit(item, lead + plain.substring(from, to) + tail, matches)
}

/** Every non-overlapping, case-insensitive occurrence of [needle] in [text]. */
fun matchRanges(text: String, needle: String): List<IntRange> {
    if (needle.isEmpty()) return emptyList()
    val out = mutableListOf<IntRange>()
    var at = text.indexOf(needle, 0, ignoreCase = true)
    while (at >= 0) {
        out += at until at + needle.length
        at = text.indexOf(needle, at + needle.length, ignoreCase = true)
    }
    return out
}
