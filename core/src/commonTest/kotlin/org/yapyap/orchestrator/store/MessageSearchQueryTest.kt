package org.yapyap.orchestrator.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MessageSearchQueryTest {

    @Test
    fun matchOf_words_areQuotedPrefixTermsJoinedByAnd() {
        assertEquals("\"hello\"* \"world\"*", MessageSearchQuery.matchOf("hello world"))
    }

    @Test
    fun terms_moreThanTheTermCap_keepsOnlyTheFirstTerms() {
        val input = (1..MessageSearchQuery.MAX_TERMS + 10).joinToString(" ") { "w$it" }

        val terms = MessageSearchQuery.terms(input)

        assertEquals(MessageSearchQuery.MAX_TERMS, terms.size)
        assertEquals("w1", terms.first())
        assertEquals("w${MessageSearchQuery.MAX_TERMS}", terms.last())
    }

    @Test
    fun terms_exactlyTheTermCapWithoutTrailingSeparator_keepsAllTerms() {
        val input = (1..MessageSearchQuery.MAX_TERMS).joinToString(" ") { "w$it" }

        assertEquals(MessageSearchQuery.MAX_TERMS, MessageSearchQuery.terms(input).size)
    }

    @Test
    fun matchOf_blankOrPunctuationOnly_isNull() {
        assertNull(MessageSearchQuery.matchOf(""))
        assertNull(MessageSearchQuery.matchOf("   \t\n"))
        assertNull(MessageSearchQuery.matchOf("\"*-:()^"))
    }

    @Test
    fun matchOf_quotes_neverSurviveIntoTheExpression() {
        assertEquals("\"a\"* \"b\"*", MessageSearchQuery.matchOf("\"a\"\"b"))
        assertEquals("\"say\"* \"hi\"*", MessageSearchQuery.matchOf("say \"hi\""))
    }

    @Test
    fun matchOf_ftsOperators_areLiteralTerms() {
        assertEquals("\"a\"* \"or\"* \"b\"*", MessageSearchQuery.matchOf("a OR b"))
        assertEquals("\"near\"* \"a\"* \"b\"*", MessageSearchQuery.matchOf("NEAR(a b)"))
        assertEquals("\"x\"* \"not\"* \"y\"*", MessageSearchQuery.matchOf("x NOT y"))
    }

    @Test
    fun matchOf_minusColonStarAndCaret_areSeparators() {
        assertEquals("\"foo\"*", MessageSearchQuery.matchOf("-foo"))
        assertEquals("\"body\"* \"secret\"*", MessageSearchQuery.matchOf("body:secret"))
        assertEquals("\"fo\"*", MessageSearchQuery.matchOf("fo*"))
        assertEquals("\"fo\"*", MessageSearchQuery.matchOf("^fo"))
        assertEquals("\"file\"* \"txt\"*", MessageSearchQuery.matchOf("file.txt"))
    }

    @Test
    fun matchOf_polishDiacriticsAndDigits_stayInsideTerms() {
        assertEquals("\"żólw\"* \"2024\"*", MessageSearchQuery.matchOf("żółw 2024"))
    }

    @Test
    fun matchOf_decomposedDiacritics_stayInsideTerms() {
        assertEquals("\"z\u0307o\u0301lw\"*", MessageSearchQuery.matchOf("z\u0307o\u0301\u0142w"))
    }

    @Test
    fun fold_lowercasesAndUnstrokesLetters_butKeepsAccentsForTheTokenizer() {
        assertEquals("zażólć lódź", MessageSearchQuery.fold("ZAŻÓŁĆ Łódź"))
        assertEquals("oddht", MessageSearchQuery.fold("ØDĐĦŦ"))
    }
}
