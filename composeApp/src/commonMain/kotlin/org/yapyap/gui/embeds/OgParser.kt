package org.yapyap.gui.embeds

import io.ktor.http.*
import kotlinx.serialization.Serializable

/** What a web page says about itself; every field but [url] is absent when the page omits it. */
@Serializable
data class PagePreview(
    val url: String,
    val siteName: String?,
    val title: String?,
    val description: String?,
    val imageUrl: String?,
    val imageWidth: Int?,
    /** The page is set up as a media player; null only for a preview stored before this field existed. */
    val playerCard: Boolean? = null,
) {
    /** A GIF site's page (Tenor, Giphy): a player card whose image is a `.gif`, shown as the bare GIF (§6.3). */
    val isGifPage: Boolean
        get() = playerCard == true && imageUrl?.substringBefore('#')?.substringBefore('?')
            ?.endsWith(".gif", ignoreCase = true) == true
}

private const val MAX_TITLE = 256
private const val MAX_DESCRIPTION = 1000
private const val MAX_OTHER = 2048

private val metaTag = Regex("""<meta\b((?:[^>"']|"[^"]*"|'[^']*')*)>""", RegexOption.IGNORE_CASE)
private val attribute = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""")
private val titleTag = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
private val entity = Regex("""&(#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|lt|gt|quot|apos);""")
private val whitespace = Regex("""\s+""")
private val videoKeys = listOf("og:video", "og:video:url", "og:video:secure_url")

/**
 * A strict scan of a page's `<head>` for Open Graph metadata (docs/modules/gui/11-files-and-embeds.md §6.2):
 * no DOM, nothing executed, input assumed hostile. `og:` values win, then `twitter:` and
 * `<meta name="description">`, then `<title>`; an image falls back to schema.org's
 * `<meta itemprop="image">` (google.com has only that).
 */
object OgParser {
    /**
     * The preview of [html], the page at [pageUrl], or null when it has no title, description or
     * image. A relative `og:image` is resolved against [pageUrl]; an image that is not http(s)
     * after that is dropped.
     */
    fun parse(html: String, pageUrl: String): PagePreview? {
        val headEnd = html.indexOf("</head>", ignoreCase = true)
        val head = if (headEnd >= 0) html.substring(0, headEnd) else html
        val meta = readMeta(head)

        val title = (meta["og:title"] ?: meta["twitter:title"] ?: readTitleTag(head))?.let { tidy(it, MAX_TITLE) }
        val description = (meta["og:description"] ?: meta["description"] ?: meta["twitter:description"])
            ?.let { tidy(it, MAX_DESCRIPTION) }
        val imageUrl =
            (meta["og:image"] ?: meta["twitter:image"] ?: meta["itemprop:image"])?.let { absoluteWebUrl(it, pageUrl) }
        val siteName = meta["og:site_name"]?.let { tidy(it, MAX_OTHER) }
        val imageWidth = meta["og:image:width"]?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val playerCard = meta["twitter:card"]?.trim()?.equals("player", ignoreCase = true) == true ||
                videoKeys.any { it in meta }

        if (title.isNullOrEmpty() && description.isNullOrEmpty() && imageUrl == null) return null
        return PagePreview(
            url = pageUrl,
            siteName = siteName?.ifEmpty { null },
            title = title?.ifEmpty { null },
            description = description?.ifEmpty { null },
            imageUrl = imageUrl,
            imageWidth = imageWidth,
            playerCard = playerCard,
        )
    }

    /**
     * Raw (still entity-encoded) `content` of each meta key, first occurrence wins. A key is the
     * tag's `property` or `name`, or `itemprop:` + its `itemprop`.
     */
    private fun readMeta(head: String): Map<String, String> {
        val found = HashMap<String, String>()
        for (tag in metaTag.findAll(head)) {
            val attributes = HashMap<String, String>()
            for (a in attribute.findAll(tag.groupValues[1])) {
                val value = a.groups[2]?.value ?: a.groups[3]?.value ?: a.groups[4]?.value ?: ""
                if (a.groupValues[1].lowercase() !in attributes) attributes[a.groupValues[1].lowercase()] = value
            }
            val key = (attributes["property"] ?: attributes["name"] ?: attributes["itemprop"]?.let { "itemprop:$it" })
                ?.trim()?.lowercase() ?: continue
            val content = attributes["content"] ?: continue
            if (key !in found) found[key] = content
        }
        return found
    }

    private fun readTitleTag(head: String): String? = titleTag.find(head)?.groupValues?.get(1)

    private fun tidy(raw: String, max: Int): String {
        val text = decodeEntities(raw).replace(whitespace, " ").trim()
        if (text.length <= max) return text
        val cut = if (text[max - 1].isHighSurrogate()) max - 1 else max
        return text.substring(0, cut)
    }

    private fun absoluteWebUrl(raw: String, pageUrl: String): String? {
        val decoded = decodeEntities(raw).trim()
        if (decoded.isEmpty() || decoded.length > MAX_OTHER) return null
        val absolute = if (decoded.startsWith("//")) "https:$decoded" else decoded
        val resolved = runCatching { URLBuilder(pageUrl).takeFrom(absolute).buildString() }.getOrNull() ?: return null
        val isWeb = Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(resolved)
        return resolved.takeIf { isWeb && it.length <= MAX_OTHER }
    }

    private fun decodeEntities(text: String): String = entity.replace(text) { match ->
        when (val name = match.groupValues[1]) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val codePoint =
                    if (name[1] == 'x' || name[1] == 'X') name.substring(2).toInt(16) else name.substring(1).toInt()
                codePointText(codePoint) ?: match.value
            }
        }
    }

    private fun codePointText(codePoint: Int): String? = when {
        codePoint == 0 || codePoint in 0xD800..0xDFFF || codePoint > 0x10FFFF -> null
        codePoint <= 0xFFFF -> codePoint.toChar().toString()
        else -> {
            val offset = codePoint - 0x10000
            charArrayOf((0xD800 + (offset shr 10)).toChar(), (0xDC00 + (offset and 0x3FF)).toChar()).concatToString()
        }
    }
}
