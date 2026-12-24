package org.yapyap.gui.embeds

/** A link in a message that may get a preview; [linkIndex] counts embeddable links in order. */
data class EmbedCandidate(val url: String, val linkIndex: Int)

/**
 * Finds the links in a message's raw text that may embed (docs/modules/gui/11-files-and-embeds.md §6.1).
 * Bare and masked http(s) links embed. Angle-wrapped links, links inside code, and other schemes do not.
 */
object EmbedExtractor {
    private val LINK = Regex("<https?://[^\\s<>]+>|\\[(.+?)]\\(([^)]+)\\)|https?://[^\\s<>]+")
    private val INLINE_CODE = Regex("`[^`\n]+`")
    private val HTTP_URL = Regex("^https?://")

    /** The links in [text] that may embed, in text order. The caller applies any cap and dismissals. */
    fun extract(text: String): List<EmbedCandidate> {
        val source = INLINE_CODE.replace(withoutFencedBlocks(text), " ")
        val found = mutableListOf<EmbedCandidate>()
        for (m in LINK.findAll(source)) {
            if (m.value.startsWith("<")) continue
            val url = m.groups[2]?.value ?: m.value
            if (!HTTP_URL.containsMatchIn(url)) continue
            found += EmbedCandidate(url, found.size)
        }
        return found
    }

    private fun withoutFencedBlocks(text: String): String {
        var inFence = false
        return text.lines().joinToString("\n") { line ->
            val fence = line.trimStart().startsWith("```")
            if (fence) inFence = !inFence
            if (fence || inFence) "" else line
        }
    }
}
