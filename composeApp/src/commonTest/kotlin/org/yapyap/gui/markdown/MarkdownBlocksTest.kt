package org.yapyap.gui.markdown

import kotlin.test.Test
import kotlin.test.assertEquals

class MarkdownBlocksTest {
    @Test
    fun splitBlocks_consecutiveLines_joinIntoOneParagraph() =
        assertEquals(listOf<Block>(Block.Para("a\nb")), splitBlocks("a\nb"))

    @Test
    fun splitBlocks_headerPrefixes_mapToLevels() =
        assertEquals(
            listOf<Block>(Block.Header(1, "a"), Block.Header(2, "b"), Block.Header(3, "c"), Block.Header(4, "d")),
            splitBlocks("# a\n## b\n### c\n###### d"),
        )

    @Test
    fun splitBlocks_fourHashes_staysAParagraph() =
        assertEquals(listOf<Block>(Block.Para("#### x")), splitBlocks("#### x"))

    @Test
    fun splitBlocks_quote_dropsTheMarker() =
        assertEquals(listOf<Block>(Block.Quote("hi"), Block.Quote("")), splitBlocks("> hi\n>"))

    @Test
    fun splitBlocks_listItems_carryOrderAndNumber() =
        assertEquals(
            listOf<Block>(Block.ListItem("a", false, 0), Block.ListItem("b", false, 0), Block.ListItem("c", true, 3)),
            splitBlocks("- a\n* b\n3. c"),
        )

    @Test
    fun splitBlocks_numberTooBigForInt_staysAParagraph() =
        assertEquals(listOf<Block>(Block.Para("99999999999. x")), splitBlocks("99999999999. x"))

    @Test
    fun splitBlocks_fence_keepsInnerMarkupAndFlushesTheParagraphBefore() =
        assertEquals(
            listOf<Block>(Block.Para("before"), Block.Code("# not a header\n- not a list"), Block.Para("after")),
            splitBlocks("before\n```\n# not a header\n- not a list\n```\nafter"),
        )

    @Test
    fun splitBlocks_unterminatedFence_runsToTheEnd() =
        assertEquals(listOf<Block>(Block.Code("x\n")), splitBlocks("```\nx"))
}
