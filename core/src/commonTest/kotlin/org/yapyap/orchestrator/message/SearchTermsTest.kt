package org.yapyap.orchestrator.message

import org.yapyap.orchestrator.runtime.message.SearchTerms
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchTermsTest {

    @Test
    fun find_matchesAtTheStartOfAWordOnly() {
        assertEquals(listOf(0..2, 4..6), SearchTerms.of("fox").find("fox foxes xfox"))
        assertEquals(emptyList(), SearchTerms.of("ox").find("fox box"))
    }

    @Test
    fun find_ignoresCase() {
        assertEquals(listOf(0..2), SearchTerms.of("QUI").find("quick"))
        assertEquals(listOf(0..2), SearchTerms.of("qui").find("QUICK"))
    }

    @Test
    fun find_foldsAccentsAndTheStrokedL() {
        assertEquals(listOf(0..3), SearchTerms.of("zolw").find("Żółw"))
        assertEquals(listOf(0..3), SearchTerms.of("żółw").find("zolw"))
    }

    @Test
    fun find_decomposedInput_matchesComposedTextAndTheOtherWayAround() {
        val decomposed = "Żółw"

        assertEquals(listOf(0..3), SearchTerms.of(decomposed).find("Żółw"))
        assertEquals(listOf(0..5), SearchTerms.of("zolw").find(decomposed))
    }

    @Test
    fun find_longestMatchingTermWinsAtAWord() {
        assertEquals(listOf(0..2), SearchTerms.of("fo foo").find("foo"))
    }

    @Test
    fun find_severalTerms_markEachOfTheirWords() {
        assertEquals(listOf(4..8, 16..18), SearchTerms.of("quick fox").find("The quick brown fox"))
    }

    @Test
    fun find_noLetterOrDigitInTheQuery_findsNothing() {
        val terms = SearchTerms.of("  !! ")

        assertTrue(terms.isEmpty)
        assertEquals(emptyList(), terms.find("anything at all"))
    }

    @Test
    fun find_emptyText_findsNothing() {
        assertFalse(SearchTerms.of("fox").isEmpty)
        assertEquals(emptyList(), SearchTerms.of("fox").find(""))
    }
}
