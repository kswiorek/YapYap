package org.yapyap.orchestrator.runtime.message

import org.yapyap.orchestrator.store.MessageSearchQuery
import org.yapyap.orchestrator.store.MessageSearchQuery.isCombiningMark
import org.yapyap.orchestrator.store.MessageSearchQuery.isTermChar

/**
 * The words of a search query, for finding where a hit matched in the text the GUI shows. It applies the
 * search's own rule (docs/modules/message-storage.md §5): each word matches as a word prefix, ignoring case and
 * accents (`zol` finds `Żółw`), so the GUI never re-implements matching; which text is shown and how a
 * match looks stay with the GUI.
 */
public class SearchTerms private constructor(private val terms: List<String>) {

    /** True when the query had no letter or digit: nothing is ever found. */
    public val isEmpty: Boolean get() = terms.isEmpty()

    /**
     * The ranges of [text] (character indices, in order, never overlapping) where a word starts with one of
     * the terms; the longest term wins at each word. Combining marks inside a match are part of its range.
     */
    public fun find(text: String): List<IntRange> {
        if (terms.isEmpty() || text.isEmpty()) return emptyList()
        val folded = StringBuilder(text.length)
        val origin = IntArray(text.length)
        text.forEachIndexed { index, char ->
            if (!char.isCombiningMark()) {
                origin[folded.length] = index
                folded.append(MessageSearchQuery.foldForMatch(char))
            }
        }
        val ranges = mutableListOf<IntRange>()
        for (start in folded.indices) {
            if (!folded[start].isTermChar() || (start > 0 && folded[start - 1].isTermChar())) continue
            val length = terms.filter { folded.startsWith(it, start) }.maxOfOrNull { it.length } ?: continue
            val end = if (start + length < folded.length) origin[start + length] else text.length
            ranges += origin[start] until end
        }
        return ranges
    }

    override fun equals(other: Any?): Boolean = other is SearchTerms && other.terms == terms

    override fun hashCode(): Int = terms.hashCode()

    override fun toString(): String = "SearchTerms($terms)"

    public companion object {
        /** The terms of [query], cut exactly as [MessagingService.search] cuts it. */
        public fun of(query: String): SearchTerms = SearchTerms(
            MessageSearchQuery.terms(query).map { term ->
                buildString { term.forEach { if (!it.isCombiningMark()) append(MessageSearchQuery.foldForMatch(it)) } }
            }.filter { it.isNotEmpty() },
        )
    }
}
