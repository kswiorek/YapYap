package org.yapyap.gui.markdown

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class InlineParserTest {
    private val hex = "ab".repeat(32)
    private val roomUuid = Uuid.random()

    @Test
    fun parseInline_plainText_isOneRun() =
        assertEquals(listOf<Inline>(Inline.Plain("hello")), parseInline("hello"))

    @Test
    fun parseInline_emphasis_mapsEachMarker() =
        assertEquals(
            listOf<Inline>(
                Inline.Styled(InlineStyle.BOLD_ITALIC, "a"),
                Inline.Plain(" "),
                Inline.Styled(InlineStyle.BOLD, "b"),
                Inline.Plain(" "),
                Inline.Styled(InlineStyle.STRIKE, "c"),
                Inline.Plain(" "),
                Inline.Styled(InlineStyle.ITALIC, "d"),
                Inline.Plain(" "),
                Inline.Styled(InlineStyle.ITALIC, "e"),
            ),
            parseInline("***a*** **b** ~~c~~ *d* _e_"),
        )

    @Test
    fun parseInline_code_isNotReadAsMarkup() =
        assertEquals(
            listOf<Inline>(Inline.Styled(InlineStyle.CODE, "**x** @everyone")),
            parseInline("`**x** @everyone`"),
        )

    @Test
    fun parseInline_sentinels_becomeUnderlineAndSpoiler() {
        val ul = "${DiscordMarkdownTransformer.UL_OPEN}u${DiscordMarkdownTransformer.UL_CLOSE}"
        val sp = "${DiscordMarkdownTransformer.SP_OPEN}s${DiscordMarkdownTransformer.SP_CLOSE}"

        assertEquals(
            listOf<Inline>(Inline.Styled(InlineStyle.UNDERLINE, "u"), Inline.Spoiler("s")),
            parseInline(ul + sp),
        )
    }

    @Test
    fun parseInline_links_coverMaskedAngleAndBare() =
        assertEquals(
            listOf<Inline>(
                Inline.Link("site", "https://a.example"),
                Inline.Plain(" "),
                Inline.Link("https://b.example", "https://b.example"),
                Inline.Plain(" "),
                Inline.Link("https://c.example", "https://c.example"),
            ),
            parseInline("[site](https://a.example) <https://b.example> https://c.example"),
        )

    @Test
    fun parseInline_mentionsAndRoomRef_areLiftedOutOfPlainText() =
        assertEquals(
            listOf<Inline>(
                Inline.Plain("hi "),
                Inline.Mention(AccountId(hex)),
                Inline.Plain(" "),
                Inline.Everyone,
                Inline.Plain(" "),
                Inline.RoomRef(RoomId(roomUuid)),
            ),
            parseInline("hi @$hex @everyone #$roomUuid"),
        )

    @Test
    fun parseInline_snakeCaseWord_isNotItalic() =
        assertEquals(listOf<Inline>(Inline.Plain("a_b_c")), parseInline("a_b_c"))
}
