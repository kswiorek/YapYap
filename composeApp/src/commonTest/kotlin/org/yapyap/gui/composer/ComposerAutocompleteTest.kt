package org.yapyap.gui.composer

import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ComposerAutocompleteTest {

    private val alice = MentionCandidate(AccountId("a".repeat(64)), "Alice")
    private val bob = MentionCandidate(AccountId("b".repeat(64)), "Bob Marlin")
    private val malice = MentionCandidate(AccountId("c".repeat(64)), "Malice")
    private val room = RoomCandidate(RoomId(Uuid.parse("123e4567-e89b-12d3-a456-426614174000")), "General")

    @Test
    fun activeQuery_atAfterSpace_returnsMentionQuery() {
        val q = activeQuery("hi @al", 6)
        assertEquals(ActiveQuery(QueryKind.MENTION, 3, "al"), q)
    }

    @Test
    fun activeQuery_bareHash_returnsEmptyRoomQuery() {
        assertEquals(ActiveQuery(QueryKind.ROOM, 0, ""), activeQuery("#", 1))
    }

    @Test
    fun activeQuery_atInsideWord_returnsNull() {
        assertNull(activeQuery("mail@host", 9))
    }

    @Test
    fun activeQuery_cursorBeforeTrigger_returnsNull() {
        assertNull(activeQuery("hi @al", 2))
    }

    @Test
    fun activeQuery_cursorInMiddleOfQuery_usesTextUpToCursor() {
        assertEquals("a", activeQuery("@alice", 2)?.query)
    }

    @Test
    fun activeQuery_colonWithOneLetter_returnsNull() {
        assertNull(activeQuery("hey :s", 6))
    }

    @Test
    fun activeQuery_colonWithTwoLetters_returnsEmojiQuery() {
        assertEquals(ActiveQuery(QueryKind.EMOJI, 4, "sm"), activeQuery("hey :sm", 7))
    }

    @Test
    fun activeQuery_timeOfDay_returnsNull() {
        assertNull(activeQuery("at 12:30", 8))
    }

    @Test
    fun activeQuery_urlScheme_returnsNull() {
        assertNull(activeQuery("see https://x", 9))
    }

    @Test
    fun activeQuery_afterSpaceFollowingQuery_returnsNull() {
        assertNull(activeQuery("@al ", 4))
    }

    @Test
    fun suggestionsFor_mentionQuery_ranksPrefixBeforeContains() {
        val result = suggestionsFor(ActiveQuery(QueryKind.MENTION, 0, "ali"), listOf(malice, alice), emptyList())
        assertEquals(listOf(alice, malice), result.map { (it as ComposerSuggestion.Member).candidate })
    }

    @Test
    fun suggestionsFor_mentionQueryIsCaseInsensitive() {
        val result = suggestionsFor(ActiveQuery(QueryKind.MENTION, 0, "BOB"), listOf(alice, bob), emptyList())
        assertEquals(1, result.size)
    }

    @Test
    fun suggestionsFor_emptyMentionQuery_listsEveryoneLast() {
        val result = suggestionsFor(ActiveQuery(QueryKind.MENTION, 0, ""), listOf(alice, bob), emptyList())
        assertEquals(3, result.size)
        assertEquals(ComposerSuggestion.Everyone, result.last())
    }

    @Test
    fun suggestionsFor_everyonePrefix_includesEveryone() {
        val result = suggestionsFor(ActiveQuery(QueryKind.MENTION, 0, "every"), listOf(alice), emptyList())
        assertEquals(listOf<ComposerSuggestion>(ComposerSuggestion.Everyone), result)
    }

    @Test
    fun suggestionsFor_noMatch_returnsEmpty() {
        assertTrue(suggestionsFor(ActiveQuery(QueryKind.MENTION, 0, "zzz"), listOf(alice), emptyList()).isEmpty())
    }

    @Test
    fun suggestionsFor_roomQuery_filtersRoomsByName() {
        val result = suggestionsFor(ActiveQuery(QueryKind.ROOM, 0, "gen"), listOf(alice), listOf(room))
        assertEquals(listOf<ComposerSuggestion>(ComposerSuggestion.Room(room)), result)
    }

    @Test
    fun suggestionsFor_emojiQuery_findsByShortcode() {
        val result = suggestionsFor(ActiveQuery(QueryKind.EMOJI, 0, "thumbsup"), emptyList(), emptyList())
        assertEquals("👍", assertIs<ComposerSuggestion.EmojiEntry>(result.first()).emoji.char)
    }

    @Test
    fun applySuggestion_member_replacesQueryWithIdTokenAndSpace() {
        val text = "hi @al there"
        val active = activeQuery(text, 6)!!
        val edit = applySuggestion(text, 6, active, ComposerSuggestion.Member(alice))
        assertEquals("hi @${"a".repeat(64)}  there", edit.text)
        assertEquals(3 + 1 + 64 + 1, edit.cursor)
    }

    @Test
    fun applySuggestion_member_producesTokenMentionMatcherRecognises() {
        val active = activeQuery("@al", 3)!!
        val edit = applySuggestion("@al", 3, active, ComposerSuggestion.Member(alice))
        val token = MentionMatcher.find(edit.text).single()
        assertEquals(alice.accountId, assertIs<MentionMatcher.Token.Mention>(token).accountId)
    }

    @Test
    fun applySuggestion_everyone_producesEveryoneToken() {
        val active = activeQuery("@ev", 3)!!
        val edit = applySuggestion("@ev", 3, active, ComposerSuggestion.Everyone)
        assertEquals("@everyone ", edit.text)
        assertIs<MentionMatcher.Token.Everyone>(MentionMatcher.find(edit.text).single())
    }

    @Test
    fun applySuggestion_room_producesRoomRefToken() {
        val active = activeQuery("#ge", 3)!!
        val edit = applySuggestion("#ge", 3, active, ComposerSuggestion.Room(room))
        assertEquals(
            room.roomId,
            assertIs<MentionMatcher.Token.RoomRef>(MentionMatcher.find(edit.text).single()).roomId
        )
    }

    @Test
    fun applySuggestion_emoji_replacesColonQueryWithoutSpace() {
        val active = activeQuery("go :fire", 8)!!
        val fire = EmojiData.search("fire").first { it.shortcode == "fire" }
        val edit = applySuggestion("go :fire", 8, active, ComposerSuggestion.EmojiEntry(fire))
        assertEquals("go 🔥", edit.text)
        assertEquals(edit.text.length, edit.cursor)
    }

    @Test
    fun insertText_withSelection_replacesSelection() {
        assertEquals(ComposerEdit("a🔥c", 3), insertText("abc", 1, 2, "🔥"))
    }

    @Test
    fun insertText_reversedSelection_isNormalised() {
        assertEquals(ComposerEdit("aXc", 2), insertText("abc", 2, 1, "X"))
    }

    @Test
    fun emojiData_shortcodesAreUnique() {
        val codes = EmojiData.all.map { it.shortcode }
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test
    fun emojiData_everyCategoryHasEntries() {
        EmojiCategory.entries.forEach { assertTrue(EmojiData.inCategory(it).isNotEmpty(), it.name) }
    }
}
