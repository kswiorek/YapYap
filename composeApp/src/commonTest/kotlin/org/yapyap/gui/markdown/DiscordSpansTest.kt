package org.yapyap.gui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_NUMBER_END
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_OPEN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DiscordSpansTest {
    private val underline = SpanStyle(textDecoration = TextDecoration.Underline)
    private val hidden = SpanStyle(color = Color.Transparent)
    private val pill = SpanStyle(fontWeight = FontWeight.Bold)
    private val reveal = LinkAnnotation.Clickable("spoiler") {}

    private fun styles(spoiler: SpanStyle = hidden, link: LinkAnnotation? = reveal) = DiscordSpanStyles(
        underline = underline,
        spoiler = { SpoilerRun(spoiler, link) },
        token = { payload -> if (payload == "e") TokenRun("@everyone", pill) else null },
    )

    @Test
    fun withDiscordSpans_noSentinels_returnsTheSameText() {
        val text = AnnotatedString("plain")
        assertSame(text, text.withDiscordSpans(styles()))
    }

    @Test
    fun withDiscordSpans_underline_dropsSentinelsAndStylesTheRange() {
        val out = AnnotatedString("a ${UL_OPEN}b$UL_CLOSE c").withDiscordSpans(styles())
        assertEquals("a b c", out.text)
        assertEquals(listOf(AnnotatedString.Range(underline, 2, 3)), out.spanStyles)
    }

    @Test
    fun withDiscordSpans_hiddenSpoiler_isStyledAndClickable() {
        val out = AnnotatedString("x ${SP_OPEN}0${SP_NUMBER_END}secret$SP_CLOSE").withDiscordSpans(styles())
        assertEquals("x secret", out.text)
        assertEquals(listOf(AnnotatedString.Range(hidden, 2, 8)), out.spanStyles)
        assertEquals(listOf(2 until 8), out.getLinkAnnotations(0, out.length).map { it.start until it.end })
    }

    @Test
    fun withDiscordSpans_revealedSpoiler_hasNoLink() {
        val out = AnnotatedString("${SP_OPEN}0${SP_NUMBER_END}s$SP_CLOSE").withDiscordSpans(styles(link = null))
        assertEquals("s", out.text)
        assertTrue(out.getLinkAnnotations(0, out.length).isEmpty())
    }

    @Test
    fun withDiscordSpans_token_isReplacedByItsRun_unknownTokenDropped() {
        val out =
            AnnotatedString("hi ${TOKEN_OPEN}e$TOKEN_CLOSE and ${TOKEN_OPEN}zzz$TOKEN_CLOSE!").withDiscordSpans(styles())
        assertEquals("hi @everyone and !", out.text)
        assertEquals(listOf(AnnotatedString.Range(pill, 3, 12)), out.spanStyles)
    }

    @Test
    fun withDiscordSpans_unpairedSentinels_areDropped() {
        val out = AnnotatedString("a${UL_CLOSE}b${TOKEN_OPEN}c").withDiscordSpans(styles())
        assertEquals("abc", out.text)
    }

    @Test
    fun withDiscordSpans_librarySpans_keepTheirPlaces() {
        val bold = SpanStyle(fontWeight = FontWeight.Bold)
        val source = buildAnnotatedString {
            append("${UL_OPEN}u$UL_CLOSE ")
            withStyle(bold) { append("bold") }
        }
        val out = source.withDiscordSpans(styles())
        assertEquals("u bold", out.text)
        assertTrue(AnnotatedString.Range(bold, 2, 6) in out.spanStyles, out.spanStyles.toString())
    }

    @Test
    fun withDiscordSpans_hiddenSpoiler_hidesTheColoursAndLinksInIt() {
        val source = buildAnnotatedString {
            append("${SP_OPEN}0$SP_NUMBER_END${TOKEN_OPEN}e$TOKEN_CLOSE ")
            withLink(LinkAnnotation.Url("https://x.y")) { withStyle(SpanStyle(Color.Red)) { append("link") } }
            append(SP_CLOSE)
        }
        val out = source.withDiscordSpans(styles())
        assertEquals("@everyone link", out.text)
        assertTrue(out.spanStyles.none { it.item.color == Color.Red })
        assertEquals(listOf<LinkAnnotation>(reveal), out.getLinkAnnotations(0, out.length).map { it.item })
    }

    @Test
    fun withDiscordSpans_underlineOverStrikethrough_showsBothLines() {
        val source = buildAnnotatedString {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append("${UL_OPEN}x$UL_CLOSE") }
        }
        val both = TextDecoration.combine(listOf(TextDecoration.LineThrough, TextDecoration.Underline))
        assertEquals(both, source.withDiscordSpans(styles()).spanStyles.last().item.textDecoration)
    }
}
