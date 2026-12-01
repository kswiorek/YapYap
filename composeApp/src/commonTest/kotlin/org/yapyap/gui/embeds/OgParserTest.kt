package org.yapyap.gui.embeds

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OgParserTest {
    private val page = "https://example.com/post/1"

    private fun parse(html: String) = OgParser.parse(html, page)

    @Test
    fun parse_ogTitleAndImage_readsBoth() {
        val result = parse(
            """<html><head>
            <meta property="og:title" content="Hello">
            <meta property="og:image" content="https://cdn.example.com/a.png">
            <meta property="og:site_name" content="Example">
            <meta property="og:image:width" content="640">
            <meta property="og:description" content="Desc">
            </head><body></body></html>""",
        )
        assertEquals(
            PagePreview(page, "Example", "Hello", "Desc", "https://cdn.example.com/a.png", 640, playerCard = false),
            result,
        )
    }

    @Test
    fun parse_contentBeforePropertyAndSingleQuotes_readsValues() {
        val result =
            parse("<head><meta content='Swapped' property='og:title'><META CONTENT=\"Up\" NAME=\"description\"></head>")
        assertEquals("Swapped", result?.title)
        assertEquals("Up", result?.description)
    }

    @Test
    fun parse_entitiesInValues_decoded() {
        val result =
            parse("""<head><meta property="og:title" content="A &amp; B &lt;i&gt; &quot;q&quot; &#39;x&#39; &#65;&#x42; &#x1F600; &bogus; &#xD800;"></head>""")
        assertEquals("A & B <i> \"q\" 'x' AB 😀 &bogus; &#xD800;", result?.title)
    }

    @Test
    fun parse_noOgTags_fallsBackToTitleTag() {
        val result = parse("<html><head><title>\n  Plain   title \n</title></head></html>")
        assertEquals("Plain title", result?.title)
        assertNull(result?.imageUrl)
    }

    @Test
    fun parse_ogTitleAndTitleTag_ogWins() {
        val result = parse("<head><title>Tag</title><meta property=\"og:title\" content=\"Og\"></head>")
        assertEquals("Og", result?.title)
    }

    @Test
    fun parse_twitterFallbacks_usedWhenOgMissing() {
        val result =
            parse("""<head><meta name="twitter:title" content="T"><meta name="twitter:image" content="https://x.example/i.jpg"></head>""")
        assertEquals("T", result?.title)
        assertEquals("https://x.example/i.jpg", result?.imageUrl)
    }

    @Test
    fun parse_noHead_scansWholeText() {
        val result = parse("""<meta property="og:title" content="Bare">""")
        assertEquals("Bare", result?.title)
    }

    @Test
    fun parse_metaAfterHeadEnd_ignored() {
        val result =
            parse("""<head><title>Real</title></head><body><meta property="og:title" content="Injected"></body>""")
        assertEquals("Real", result?.title)
    }

    @Test
    fun parse_hugeValues_capped() {
        val result = parse(
            "<head><meta property=\"og:title\" content=\"${"t".repeat(5000)}\">" +
                    "<meta property=\"og:description\" content=\"${"d".repeat(5000)}\"></head>",
        )
        assertEquals(256, result?.title?.length)
        assertEquals(1000, result?.description?.length)
    }

    @Test
    fun parse_hugeImageUrl_dropped() {
        val result =
            parse("<head><title>T</title><meta property=\"og:image\" content=\"https://e.com/${"a".repeat(3000)}\"></head>")
        assertNull(result?.imageUrl)
    }

    @Test
    fun parse_relativeImage_resolvedAgainstPage() {
        assertEquals(
            "https://example.com/img/a.png",
            parse("""<head><meta property="og:image" content="/img/a.png"></head>""")?.imageUrl
        )
        assertEquals(
            "https://example.com/post/b.png",
            parse("""<head><meta property="og:image" content="b.png"></head>""")?.imageUrl
        )
    }

    @Test
    fun parse_protocolRelativeImage_usesHttps() {
        assertEquals(
            "https://cdn.example.com/a.png",
            parse("""<head><meta property="og:image" content="//cdn.example.com/a.png"></head>""")?.imageUrl
        )
    }

    @Test
    fun parse_nonWebImageSchemes_dropped() {
        assertNull(parse("""<head><title>T</title><meta property="og:image" content="javascript:alert(1)"></head>""")?.imageUrl)
        assertNull(parse("""<head><title>T</title><meta property="og:image" content="data:image/png;base64,AAAA"></head>""")?.imageUrl)
        assertNull(parse("""<head><title>T</title><meta property="og:image" content="ftp://x.example/a.png"></head>""")?.imageUrl)
    }

    @Test
    fun parse_malformedTags_doesNotThrowAndReadsWhatIsValid() {
        val result = parse(
            "<head><meta property=og:title content=Unquoted><meta property=\"og:description\" content=\"never closed>" +
                    "<meta <meta ><meta property='og:site_name' content='Site'></head>",
        )
        assertEquals("Unquoted", result?.title)
    }

    @Test
    fun parse_gtInsideQuotedContent_keptInValue() {
        val result = parse("""<head><meta property="og:title" content="a > b"></head>""")
        assertEquals("a > b", result?.title)
    }

    @Test
    fun parse_nothingUsable_returnsNull() {
        assertNull(parse("<html><head><meta charset=\"utf-8\"></head><body>hi</body></html>"))
        assertNull(parse(""))
    }

    @Test
    fun parse_firstOccurrenceWins() {
        val result =
            parse("""<head><meta property="og:title" content="First"><meta property="og:title" content="Second"></head>""")
        assertEquals("First", result?.title)
    }

    @Test
    fun parse_onlyItempropImage_usesItResolved() {
        val html = """<head><title>Google</title><meta content="/images/logo.png" itemprop="image"></head>"""

        val preview = OgParser.parse(html, "https://www.google.com/")

        assertEquals("https://www.google.com/images/logo.png", preview?.imageUrl)
    }

    @Test
    fun parse_ogImageAndItempropImage_prefersOg() {
        val html = """<head><meta property="og:image" content="https://a.example/og.png">""" +
                """<meta itemprop="image" content="https://a.example/schema.png"></head>"""

        assertEquals("https://a.example/og.png", OgParser.parse(html, "https://a.example/")?.imageUrl)
    }

    @Test
    fun parse_twitterCardPlayerAnyCase_setsPlayerCard() {
        val result = parse("<head><title>T</title><meta name=\"twitter:card\" content=\" Player \"></head>")
        assertEquals(true, result?.playerCard)
    }

    @Test
    fun parse_ogVideoVariants_setPlayerCard() {
        for (key in listOf("og:video", "og:video:url", "og:video:secure_url")) {
            val result =
                parse("<head><title>T</title><meta property=\"$key\" content=\"https://v.example/a.mp4\"></head>")
            assertEquals(true, result?.playerCard, key)
        }
    }

    @Test
    fun parse_summaryCardAndNoVideo_playerCardFalse() {
        val result = parse("<head><title>T</title><meta name=\"twitter:card\" content=\"summary\"></head>")
        assertEquals(false, result?.playerCard)
    }

    @Test
    fun parse_tenorHead_isGifPage() {
        val result = parse(
            """<head><title>Cat falling</title>
            <meta name="twitter:card" content="player">
            <meta name="twitter:image" content="https://media1.tenor.com/m/8RjsJinq64MAAAAC/cat-falling.gif">
            <meta property="og:site_name" content="Tenor"></head>""",
        )
        assertTrue(result!!.isGifPage)
    }

    @Test
    fun isGifPage_playerCardWithJpg_isFalse() {
        val result = parse(
            "<head><meta name=\"twitter:card\" content=\"player\"><meta property=\"og:image\" content=\"https://c.example/a.jpg\"></head>",
        )
        assertFalse(result!!.isGifPage)
    }

    @Test
    fun isGifPage_gifWithoutPlayerCard_isFalse() {
        val result = parse("<head><meta property=\"og:image\" content=\"https://c.example/a.gif\"></head>")
        assertFalse(result!!.isGifPage)
    }

    @Test
    fun isGifPage_queryAfterGif_isTrue() {
        val result = parse(
            "<head><meta name=\"twitter:card\" content=\"player\"><meta property=\"og:image\" content=\"https://c.example/A.GIF?w=200#x\"></head>",
        )
        assertTrue(result!!.isGifPage)
    }

    @Test
    fun isGifPage_storedBeforePlayerCardExisted_isFalse() {
        assertFalse(PagePreview(page, null, null, null, "https://c.example/a.gif", null).isGifPage)
    }
}
