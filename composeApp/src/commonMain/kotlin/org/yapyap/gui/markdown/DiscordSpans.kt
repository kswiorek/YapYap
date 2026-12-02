package org.yapyap.gui.markdown

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_OPEN

/** How one token (a mention, room reference or timestamp) is drawn: its text, style and click. */
class TokenRun(val text: String, val style: SpanStyle, val link: LinkAnnotation? = null)

/**
 * How [withDiscordSpans] draws the Discord-only spans. [token] maps a token payload (see
 * [DiscordMarkdownTransformer.TOKEN_USER] and the others) to its run, or null to drop it.
 * [spoiler] is the style of a hidden spoiler and [spoilerLink] reveals it; both are null once
 * spoilers are revealed.
 */
class DiscordSpanStyles(
    val underline: SpanStyle,
    val spoiler: SpanStyle?,
    val spoilerLink: LinkAnnotation?,
    val token: (payload: String) -> TokenRun?,
)

/**
 * Turns the sentinels [DiscordMarkdownTransformer] left in the text into spans, after the markdown
 * library built the rest: the sentinel characters go, underline and spoiler ranges get their
 * style, and each token is replaced by its run. A sentinel without its pair is dropped. Spans the
 * library set (bold, links, code) keep their places.
 */
fun AnnotatedString.withDiscordSpans(styles: DiscordSpanStyles): AnnotatedString {
    if (text.none { it in UL_OPEN..TOKEN_CLOSE }) return this
    val source = this
    val underlines = mutableListOf<IntRange>()
    val spoilers = mutableListOf<IntRange>()
    return buildAnnotatedString {
        var segment = 0
        var underlineStart = -1
        var spoilerStart = -1
        var i = 0
        fun flush(to: Int) {
            if (to > segment) append(source.subSequence(segment, to))
        }
        while (i < source.length) {
            when (source.text[i]) {
                UL_OPEN, UL_CLOSE, SP_OPEN, SP_CLOSE -> {
                    flush(i)
                    when (source.text[i]) {
                        UL_OPEN -> underlineStart = length
                        UL_CLOSE -> if (underlineStart >= 0) underlines += underlineStart until length
                        SP_OPEN -> spoilerStart = length
                        else -> if (spoilerStart >= 0) spoilers += spoilerStart until length
                    }
                    segment = i + 1
                }

                TOKEN_OPEN -> {
                    flush(i)
                    val close = source.text.indexOf(TOKEN_CLOSE, i + 1)
                    if (close >= 0) {
                        styles.token(source.text.substring(i + 1, close))?.let { run ->
                            val start = length
                            pushStyle(run.style)
                            append(run.text)
                            pop()
                            run.link?.let { addLinkAnnotation(it, start, length) }
                        }
                        i = close
                    }
                    segment = i + 1
                }

                TOKEN_CLOSE -> {
                    flush(i)
                    segment = i + 1
                }
            }
            i++
        }
        flush(source.length)
        underlines.filter { !it.isEmpty() }.forEach { addStyle(styles.underline, it.first, it.last + 1) }
        spoilers.filter { !it.isEmpty() }.forEach { range ->
            styles.spoiler?.let { addStyle(it, range.first, range.last + 1) }
            styles.spoilerLink?.let { addLinkAnnotation(it, range.first, range.last + 1) }
        }
    }
}

private fun AnnotatedString.Builder.addLinkAnnotation(link: LinkAnnotation, start: Int, end: Int) {
    when (link) {
        is LinkAnnotation.Url -> addLink(link, start, end)
        is LinkAnnotation.Clickable -> addLink(link, start, end)
    }
}
