package org.yapyap.gui.mentions

import org.yapyap.protocol.AccountId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MentionMatcherTest {

    private val alice = AccountId("a".repeat(64))
    private val bob = AccountId("b".repeat(64))

    @Test
    fun find_hexMention_returnsMentionToken() {
        val tokens = MentionMatcher.find("hello @${"a".repeat(64)} bye")
        assertEquals(1, tokens.size)
        val t = tokens.first() as MentionMatcher.Token.Mention
        assertEquals(alice, t.accountId)
    }

    @Test
    fun find_freeformName_returnsNoTokens() {
        assertTrue(MentionMatcher.find("hello @alice, how are you").isEmpty())
    }

    @Test
    fun find_everyoneText_returnsEveryoneToken() {
        val tokens = MentionMatcher.find("@everyone listen up")
        assertEquals(1, tokens.size)
        assertTrue(tokens.first() is MentionMatcher.Token.Everyone)
    }

    @Test
    fun mentionsMe_localIdMention_isTrueOnlyForThatAccount() {
        assertTrue(MentionMatcher.mentionsMe("ping @${"a".repeat(64)}", alice))
        assertFalse(MentionMatcher.mentionsMe("ping @${"b".repeat(64)}", alice))
    }

    @Test
    fun mentionsMe_everyoneText_isTrue() {
        assertTrue(MentionMatcher.mentionsMe("@everyone hi", bob))
    }

    @Test
    fun find_mentionsAmongDisplayNames_returnsEachMention() {
        // Matching is on the rigid 64-hex token, so names are irrelevant to detection.
        val text = "hi @${"a".repeat(64)} and @${"b".repeat(64)}!"
        assertEquals(2, MentionMatcher.find(text).size)
    }

    @Test
    fun find_garbageInput_doesNotThrow() {
        MentionMatcher.find("@ @@@ ### #nope <t:bad> \uE000\uE001")
        MentionMatcher.mentionsMe("", alice)
    }
}
