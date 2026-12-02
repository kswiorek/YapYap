package org.yapyap.gui.markdown

import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.transform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscordMarkdownTransformerTest {

    @Test
    fun transform_underline_isMarkedWithSentinels() {
        assertEquals("hello ${UL_OPEN}world$UL_CLOSE bye", transform("hello __world__ bye"))
    }

    @Test
    fun transform_spoiler_isMarkedWithSentinels() {
        assertEquals("a ${SP_OPEN}secret$SP_CLOSE b", transform("a ||secret|| b"))
    }

    @Test
    fun transform_inlineCode_negatesFormatting() {
        val out = transform("`__not underline__` and `||not spoiler||`")
        assertEquals("`__not underline__` and `||not spoiler||`", out)
    }

    @Test
    fun transform_multiLineFence_keepsItsCodeAndLanguage() {
        val out = transform("```kotlin\nval x = __no__\n```\nafter __yes__")
        assertTrue(out.startsWith("```kotlin\nval x = __no__\n```\n"), out)
        assertTrue(out.endsWith("after ${UL_OPEN}yes$UL_CLOSE"), out)
    }

    @Test
    fun transform_singleLineFence_becomesAFenceWithItsCode() {
        // The bug this layer exists for: the code on the fence's own line was dropped.
        assertEquals("```\nfun main() = println(1)\n```", transform("```fun main() = println(1)```"))
    }

    @Test
    fun transform_fenceInsideAParagraph_getsItsOwnLines() {
        assertEquals("before \n```\nblock\n```\n after", transform("before ```block``` after"))
    }

    @Test
    fun transform_closingFenceAfterCode_closesTheBlock() {
        assertEquals("```\nline one\nline two\n```", transform("```line one\nline two```"))
    }

    @Test
    fun transform_unterminatedFence_staysText() {
        assertEquals("```not closed", transform("```not closed"))
    }

    @Test
    fun transform_forgedPrivateUse_isStripped() {
        assertEquals("x fake y", transform("x \uE000fake\uE001 y"))
        assertFalse(transform("\uE004u:abc\uE005").contains(TOKEN_OPEN))
    }

    @Test
    fun transform_quoteToEnd_quotesEveryLine() {
        assertEquals("> line one\n> line two", transform(">>> line one\nline two"))
    }

    @Test
    fun transform_subtext_becomesALevelSixHeading() {
        assertEquals("###### small text", transform("-# small text"))
    }

    @Test
    fun transform_commonMarkOnlySyntax_isEscaped() {
        assertEquals("\\![alt](https://x.y/a.png)", transform("![alt](https://x.y/a.png)"))
        assertEquals("\\<b>hi\\</b>", transform("<b>hi</b>"))
        assertEquals("\\#### deep", transform("#### deep"))
        assertEquals("text\n\\---", transform("text\n---"))
        assertEquals("a | b\n--\\|--", transform("a | b\n--|--"))
        assertEquals("\\+ plus", transform("+ plus"))
        assertEquals("1\\) one", transform("1) one"))
        assertEquals("\\>no space", transform(">no space"))
        assertEquals("\\[ref]: https://x.y", transform("[ref]: https://x.y"))
    }

    @Test
    fun transform_fourSpaceIndent_isKeptAsTextNotCode() {
        assertEquals("\u00A0\u00A0\u00A0\u00A0indented", transform("    indented"))
        assertEquals("    - nested item", transform("    - nested item"))
    }

    @Test
    fun transform_discordSyntax_isLeftForTheParser() {
        assertEquals("# Heading\n- item\n1. first\n> quote", transform("# Heading\n- item\n1. first\n> quote"))
        assertEquals("<https://suppressed.example>", transform("<https://suppressed.example>"))
    }

    @Test
    fun transform_mentionsAndRooms_becomeTokens() {
        val hex = "ab".repeat(32)
        val room = "123e4567-e89b-12d3-a456-426614174000"
        assertEquals(
            "${TOKEN_OPEN}u:$hex$TOKEN_CLOSE ${TOKEN_OPEN}e$TOKEN_CLOSE ${TOKEN_OPEN}r:$room$TOKEN_CLOSE",
            transform("@$hex @everyone #$room"),
        )
    }

    @Test
    fun transform_mentionInsideCode_staysText() {
        assertEquals("`@everyone`", transform("`@everyone`"))
    }

    @Test
    fun transform_timestamp_becomesAToken_withTheDefaultStyle() {
        assertEquals("${TOKEN_OPEN}t:1700000000:R$TOKEN_CLOSE", transform("<t:1700000000:R>"))
        assertEquals("${TOKEN_OPEN}t:1700000000:f$TOKEN_CLOSE", transform("<t:1700000000>"))
    }

    @Test
    fun stripToPlain_removesFormatting() {
        assertEquals("bold and italic", DiscordMarkdownTransformer.stripToPlain("**bold** and *italic*"))
        assertEquals("link", DiscordMarkdownTransformer.stripToPlain("[link](https://example.com)"))
        assertEquals("secret", DiscordMarkdownTransformer.stripToPlain("||secret||"))
        assertEquals("anything", DiscordMarkdownTransformer.stripToPlain("```anything```"))
        assertEquals("val x", DiscordMarkdownTransformer.stripToPlain("```kotlin\nval x```"))
    }
}
