package org.yapyap.orchestrator.store

/**
 * Turns what a user typed into an FTS5 `MATCH` expression (docs/modules/message-storage.md §5). User input never
 * reaches `MATCH` as FTS syntax: it is cut into terms at everything that is not a letter, digit or
 * combining mark, so no quote, operator or column filter survives, and each term is quoted (a phrase of one
 * token) with a trailing `*` for prefix matching. Terms are joined with spaces, which FTS5 reads as AND.
 *
 * Text is [fold]ed before it is indexed and before it is matched: the tokenizer drops accents (`ż` `ó` `ć`)
 * but cannot fold letters that are not an accented form of another, so `ł` would never match `l`.
 */
internal object MessageSearchQuery {

    private val unaccentedLetters = mapOf('ł' to 'l', 'ø' to 'o', 'đ' to 'd', 'ħ' to 'h', 'ŧ' to 't')

    /** [text] lowercased, with the stroked letters the FTS tokenizer cannot unaccent (`ł`, `ø`, `đ`, `ħ`, `ŧ`) replaced by their base letter. */
    fun fold(text: String): String {
        val lower = text.lowercase()
        return buildString(lower.length) {
            for (char in lower) append(unaccentedLetters[char] ?: char)
        }
    }

    /** The largest `limit` a search may ask for. */
    const val MAX_LIMIT: Int = 200

    /** Terms beyond this many are ignored, so a pasted paragraph cannot become a huge AND query. */
    const val MAX_TERMS: Int = 16

    /** The [fold]ed terms of [input], in order, at most [MAX_TERMS]; empty when it holds no letter or digit. */
    fun terms(input: String): List<String> {
        val terms = mutableListOf<String>()
        val term = StringBuilder()
        for (char in fold(input)) {
            if (char.isTermChar()) {
                term.append(char)
            } else if (term.isNotEmpty()) {
                terms += term.toString()
                term.clear()
                if (terms.size == MAX_TERMS) return terms
            }
        }
        if (term.isNotEmpty()) terms += term.toString()
        return terms
    }

    /** The `MATCH` expression for [input], or null when it has no term (nothing to search for). */
    fun matchOf(input: String): String? =
        terms(input).takeIf { it.isNotEmpty() }?.joinToString(" ") { "\"$it\"*" }

    /**
     * [char] as display-text matching compares it: lowercased, stroked letters ([fold]) and the accented
     * Latin letters the FTS tokenizer unaccents (`remove_diacritics 2`) replaced by their base letter, so a
     * match found here is one the index made. Used by `SearchTerms`, which skips combining marks itself.
     */
    fun foldForMatch(char: Char): Char {
        val lower = char.lowercaseChar()
        return unaccentedLetters[lower] ?: accentedLetters[lower] ?: lower
    }

    private val accentedLetters: Map<Char, Char> = buildMap {
        mapOf(
            'a' to "àáâãäåāăą", 'c' to "çćĉċč", 'd' to "ď", 'e' to "èéêëēĕėęě", 'g' to "ĝğġģ", 'h' to "ĥ",
            'i' to "ìíîïĩīĭįı", 'j' to "ĵ", 'k' to "ķ", 'l' to "ĺļľŀ", 'n' to "ñńņň", 'o' to "òóôõöōŏő",
            'r' to "ŕŗř", 's' to "śŝşš", 't' to "ţť", 'u' to "ùúûüũūŭůűų", 'w' to "ŵ", 'y' to "ýÿŷ", 'z' to "źżž",
        ).forEach { (base, accented) -> accented.forEach { put(it, base) } }
    }

    fun Char.isCombiningMark(): Boolean =
        category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK

    fun Char.isTermChar(): Boolean = isLetterOrDigit() || isCombiningMark()
}
