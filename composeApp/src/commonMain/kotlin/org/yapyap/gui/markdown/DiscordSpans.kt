package org.yapyap.gui.markdown

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_NUMBER_END
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.SP_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.TOKEN_OPEN
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_CLOSE
import org.yapyap.gui.markdown.DiscordMarkdownTransformer.UL_OPEN

/** How one token (a mention, room reference or timestamp) is drawn: its text, style and click. */
class TokenRun(val text: String, val style: SpanStyle, val link: LinkAnnotation? = null)

/** How a spoiler is drawn: its [style], and the click that [reveal]s it while it is hidden, null once it is revealed. */
class SpoilerRun(val style: SpanStyle, val reveal: LinkAnnotation?)

/**
 * How [withDiscordSpans] draws the Discord-only spans. [token] maps a token payload (see
 * [DiscordMarkdownTransformer.TOKEN_USER] and the others) to its run, or null to drop it. [spoiler] maps the number of
 * a spoiler in its message to its run.
 */
class DiscordSpanStyles(
    val underline: SpanStyle,
    val spoiler: (number: Int) -> SpoilerRun,
    val token: (payload: String) -> TokenRun?,
)

/**
 * Turns the sentinels [DiscordMarkdownTransformer] left in the text into spans, after the markdown
 * library built the rest: the sentinel characters go, underline and spoiler ranges get their
 * style, and each token is replaced by its run. A sentinel without its pair is dropped. Spans the
 * library set (bold, links, code) keep their places; in a hidden spoiler only those that shape the
 * letters stay, so nothing in it shows or can be clicked.
 */
fun AnnotatedString.withDiscordSpans(styles: DiscordSpanStyles): AnnotatedString {
    if (text.none { it in DiscordMarkdownTransformer.SENTINELS }) return this
    val source = this
    val underlines = mutableListOf<IntRange>()
    val spoilers = mutableListOf<Pair<IntRange, SpoilerRun>>()
    val resolved = buildAnnotatedString {
        var segment = 0
        var underlineStart = -1
        var spoilerStart = -1
        var spoiler = 0
        var i = 0
        fun flush(to: Int) {
            if (to > segment) append(source.subSequence(segment, to))
        }
        while (i < source.length) {
            val char = source.text[i]
            if (char in DiscordMarkdownTransformer.SENTINELS) {
                flush(i)
                when (char) {
                    UL_OPEN -> underlineStart = length
                    UL_CLOSE -> if (underlineStart >= 0) underlines += underlineStart until length
                    SP_OPEN -> {
                        val end = source.text.indexOf(SP_NUMBER_END, i + 1)
                        source.text.substring(i + 1, maxOf(end, i + 1)).toIntOrNull()?.let {
                            spoiler = it
                            spoilerStart = length
                            i = end
                        }
                    }

                    SP_CLOSE -> {
                        if (spoilerStart in 0..<length) spoilers += (spoilerStart until length) to styles.spoiler(spoiler)
                        spoilerStart = -1
                    }

                    TOKEN_OPEN -> {
                        val close = source.text.indexOf(TOKEN_CLOSE, i + 1)
                        if (close >= 0) {
                            styles.token(source.text.substring(i + 1, close))?.let { appendRun(it) }
                            i = close
                        }
                    }
                }
                segment = i + 1
            }
            i++
        }
        flush(source.length)
    }
    return resolved.withUnderlines(underlines.filter { !it.isEmpty() }, styles.underline).withSpoilers(spoilers)
}

private fun AnnotatedString.Builder.appendRun(run: TokenRun) {
    val start = length
    pushStyle(run.style)
    append(run.text)
    pop()
    run.link?.let { addLinkAnnotation(it, start, length) }
}

/** Underlines [ranges]; where a line already goes through the text, both lines show. */
private fun AnnotatedString.withUnderlines(ranges: List<IntRange>, underline: SpanStyle): AnnotatedString {
    if (ranges.isEmpty()) return this
    val source = this
    return buildAnnotatedString {
        append(source)
        for (range in ranges) {
            addStyle(underline, range.first, range.last + 1)
            source.spanStyles.forEach { span ->
                val line = span.item.textDecoration ?: return@forEach
                val start = maxOf(span.start, range.first)
                val end = minOf(span.end, range.last + 1)
                val both = TextDecoration.combine(listOfNotNull(line, underline.textDecoration))
                if (start < end) addStyle(SpanStyle(textDecoration = both), start, end)
            }
        }
    }
}

private fun AnnotatedString.withSpoilers(spoilers: List<Pair<IntRange, SpoilerRun>>): AnnotatedString {
    if (spoilers.isEmpty()) return this
    val source = this
    return buildAnnotatedString {
        var position = 0
        for ((range, run) in spoilers) {
            append(source.subSequence(position, range.first))
            position = range.last + 1
            val content = source.subSequence(range.first, position)
            withStyle(run.style) {
                if (run.reveal == null) append(content) else append(lettersOnly(content))
            }
            run.reveal?.let { addLinkAnnotation(it, range.first, position) }
        }
        append(source.subSequence(position, source.length))
    }
}

/** [content] with only the styles that decide how wide its letters are: no colours, lines or links. */
private fun lettersOnly(content: AnnotatedString): AnnotatedString = AnnotatedString(
    content.text,
    content.spanStyles.map {
        val shape = SpanStyle(
            fontSize = it.item.fontSize,
            fontWeight = it.item.fontWeight,
            fontStyle = it.item.fontStyle,
            fontFamily = it.item.fontFamily,
        )
        AnnotatedString.Range(shape, it.start, it.end)
    },
)

private fun AnnotatedString.Builder.addLinkAnnotation(link: LinkAnnotation, start: Int, end: Int) {
    when (link) {
        is LinkAnnotation.Url -> addLink(link, start, end)
        is LinkAnnotation.Clickable -> addLink(link, start, end)
    }
}
