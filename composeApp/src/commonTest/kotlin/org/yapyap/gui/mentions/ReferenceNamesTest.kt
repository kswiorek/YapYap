package org.yapyap.gui.mentions

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.uuid.Uuid

class ReferenceNamesTest {
    private val ada = AccountId("a".repeat(64))
    private val stranger = AccountId("b".repeat(64))
    private val room = RoomId(Uuid.parse("12345678-1234-1234-1234-123456789abc"))
    private val names = ReferenceNames(mapOf(ada to "Ada"), mapOf(room to "general"), "Unknown user", "unknown-room")
    private val mention = "@${ada.id}"
    private val roomRef = "#${room.value}"

    @Test
    fun resolve_replacesEveryReferenceWithItsName() {
        assertEquals(
            "hi @Ada in #general, @everyone and @Unknown user",
            names.resolve("hi $mention in $roomRef, @everyone and @${stranger.id}"),
        )
    }

    @Test
    fun transformation_showsNamesAndNeverTheIds() {
        val shown = ReferenceTransformation(names, SpanStyle()).filter(AnnotatedString("x $mention y"))

        assertEquals("x @Ada y", shown.text.text)
        assertFalse(ada.id in shown.text.text)
    }

    @Test
    fun transformation_mapsEveryOffsetInsideATokenToItsEdges() {
        val text = "x $mention y"
        val mapping = ReferenceTransformation(names, SpanStyle()).filter(AnnotatedString(text)).offsetMapping
        val tokenEnd = 2 + mention.length

        assertEquals(2, mapping.originalToTransformed(2))
        assertEquals(6, mapping.originalToTransformed(10))
        assertEquals(8, mapping.originalToTransformed(text.length))
        assertEquals(2, mapping.transformedToOriginal(3))
        assertEquals(tokenEnd, mapping.transformedToOriginal(5))
        assertEquals(text.length, mapping.transformedToOriginal(8))
    }

    @Test
    fun keepReferencesWhole_backspaceAtATokensEnd_removesTheWholeToken() {
        val old = TextFieldValue("hi $mention", TextRange(3 + mention.length))
        val new = TextFieldValue("hi " + mention.dropLast(1), TextRange(2 + mention.length))

        assertEquals(TextFieldValue("hi ", TextRange(3)), keepReferencesWhole(old, new))
    }

    @Test
    fun keepReferencesWhole_typingStraightAfterAToken_addsASpaceFirst() {
        val old = TextFieldValue(mention, TextRange(mention.length))
        val new = TextFieldValue(mention + "a", TextRange(mention.length + 1))

        assertEquals(TextFieldValue("$mention a", TextRange(mention.length + 2)), keepReferencesWhole(old, new))
    }

    @Test
    fun keepReferencesWhole_cursorMovedIntoAToken_stepsOverIt() {
        val text = "x $mention y"
        val old = TextFieldValue(text, TextRange(2))

        assertEquals(
            TextRange(2 + mention.length),
            keepReferencesWhole(old, old.copy(selection = TextRange(3))).selection
        )
        val atEnd = old.copy(selection = TextRange(2 + mention.length))
        assertEquals(
            TextRange(2),
            keepReferencesWhole(atEnd, atEnd.copy(selection = TextRange(1 + mention.length))).selection
        )
    }

    @Test
    fun keepReferencesWhole_plainEdits_passThrough() {
        val old = TextFieldValue("hello", TextRange(5))
        val new = TextFieldValue("hello!", TextRange(6))

        assertEquals(new, keepReferencesWhole(old, new))
    }
}
