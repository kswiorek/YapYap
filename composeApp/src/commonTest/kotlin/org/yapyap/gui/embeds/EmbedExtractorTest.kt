package org.yapyap.gui.embeds

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmbedExtractorTest {

    @Test
    fun extract_bareUrl_embeds() {
        val actual = EmbedExtractor.extract("see https://example.org/page now")
        val expected = listOf(EmbedCandidate("https://example.org/page", 0))
        assertEquals(expected, actual)
    }

    @Test
    @Suppress("HttpUrlsUsage")
    fun extract_bareHttpUrl_embeds() {
        val actual = EmbedExtractor.extract("http://example.org")
        val expected = listOf(EmbedCandidate("http://example.org", 0))
        assertEquals(expected, actual)
    }

    @Test
    fun extract_maskedLink_embedsUrlPart() {
        val actual = EmbedExtractor.extract("read [the article](https://example.org/a) please")
        val expected = listOf(EmbedCandidate("https://example.org/a", 0))
        assertEquals(expected, actual)
    }

    @Test
    fun extract_angleWrappedUrl_doesNotEmbed() {
        val actual = EmbedExtractor.extract("<https://example.org/quiet>")
        assertTrue(actual.isEmpty())
    }

    @Test
    fun extract_angleWrappedUrl_innerUrlIsNotPickedUpAsBare() {
        val actual = EmbedExtractor.extract("<https://example.org/quiet> and https://example.org/loud")
        val expected = listOf(EmbedCandidate("https://example.org/loud", 0))
        assertEquals(expected, actual)
    }

    @Test
    fun extract_linkInsideInlineCode_doesNotEmbed() {
        val actual = EmbedExtractor.extract("use `https://example.org/code` here")
        assertTrue(actual.isEmpty())
    }

    @Test
    fun extract_linkInsideFencedBlock_doesNotEmbed() {
        val text = "before\n```\nhttps://example.org/fenced\n[x](https://example.org/masked)\n```\nafter"
        val actual = EmbedExtractor.extract(text)
        assertTrue(actual.isEmpty())
    }

    @Test
    fun extract_nonHttpScheme_doesNotEmbed() {
        val actual = EmbedExtractor.extract("ftp://example.org/file and mailto:a@example.org")
        assertTrue(actual.isEmpty())
    }

    @Test
    fun extract_maskedLinkWithNonHttpUrl_doesNotEmbed() {
        val actual = EmbedExtractor.extract("[file](ftp://example.org/file)")
        assertTrue(actual.isEmpty())
    }

    @Test
    fun extract_severalLinks_linkIndexCountsEmbeddableLinksOnly() {
        val text = "[a](https://example.org/1) <https://example.org/2> `https://example.org/3` " +
                "[b](ftp://example.org/4) https://example.org/5"
        val actual = EmbedExtractor.extract(text)
        val expected = listOf(
            EmbedCandidate("https://example.org/1", 0),
            EmbedCandidate("https://example.org/5", 1),
        )
        assertEquals(expected, actual)
    }

    @Test
    fun extract_noLinks_returnsEmpty() {
        val actual = EmbedExtractor.extract("just some words, no links at all")
        assertTrue(actual.isEmpty())
    }
}
