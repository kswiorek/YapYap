package org.yapyap.gui.markdown

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import org.yapyap.gui.theme.YapColors
import org.yapyap.orchestrator.runtime.message.SearchTerms

/** This text with every place [terms] match marked, and its other styles kept; unchanged when nothing matches. */
fun AnnotatedString.withSearchHighlight(terms: SearchTerms, colors: YapColors): AnnotatedString {
    val ranges = terms.find(text)
    if (ranges.isEmpty()) return this
    val mark = SpanStyle(background = colors.mentionBg, color = colors.mentionFg, fontWeight = FontWeight.Medium)
    return buildAnnotatedString {
        append(this@withSearchHighlight)
        ranges.forEach { addStyle(mark, it.first, it.last + 1) }
    }
}

/** [text] as an [AnnotatedString] with the matches of [terms] marked; plain text when [terms] is null. */
fun highlighted(text: String, terms: SearchTerms?, colors: YapColors): AnnotatedString =
    AnnotatedString(text).let { if (terms == null) it else it.withSearchHighlight(terms, colors) }
