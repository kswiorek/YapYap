package org.yapyap.gui.markdown

sealed interface Block {
    data class Code(val text: String) : Block
    data class Header(val level: Int, val text: String) : Block
    data class Quote(val text: String) : Block
    data class ListItem(val text: String, val ordered: Boolean, val number: Int) : Block
    data class Para(val text: String) : Block
}

private const val FENCE = "```"

/** Longest prefix first: `######` is the subtext marker [DiscordMarkdownTransformer] emits. */
private val HEADER_PREFIXES = listOf("###### " to 4, "### " to 3, "## " to 2, "# " to 1)
private val ORDERED_ITEM = Regex("^(?<number>\\d+)\\.\\s+")

/** Splits [DiscordMarkdownTransformer.transform] output into code fences, headers, quotes, list items and paragraphs. */
fun splitBlocks(text: String): List<Block> {
    val out = mutableListOf<Block>()
    var inCode = false
    val codeBuf = StringBuilder()
    val paraBuf = mutableListOf<String>()
    fun flushPara() {
        if (paraBuf.isNotEmpty()) {
            out += Block.Para(paraBuf.joinToString("\n"))
            paraBuf.clear()
        }
    }
    for (line in text.lines()) {
        if (line.trimStart().startsWith(FENCE)) {
            if (inCode) {
                out += Block.Code(codeBuf.toString().trimEnd('\n'))
                codeBuf.clear()
            } else {
                flushPara()
            }
            inCode = !inCode
            continue
        }
        if (inCode) {
            codeBuf.appendLine(line)
            continue
        }
        val block = lineBlock(line.trimStart())
        if (block == null) {
            paraBuf += line
        } else {
            flushPara()
            out += block
        }
    }
    if (inCode) out += Block.Code(codeBuf.toString())
    flushPara()
    return out
}

/** The block a non-code line starts, or null when it continues a paragraph. */
private fun lineBlock(trimmed: String): Block? {
    HEADER_PREFIXES.firstOrNull { trimmed.startsWith(it.first) }?.let { (prefix, level) ->
        return Block.Header(level, trimmed.removePrefix(prefix))
    }
    if (trimmed.startsWith("> ") || trimmed == ">") return Block.Quote(trimmed.removePrefix(">").trimStart())
    val ordered = ORDERED_ITEM.find(trimmed)
    val number = ordered?.groups?.get("number")?.value?.toIntOrNull()
    if (ordered != null && number != null) {
        return Block.ListItem(trimmed.substring(ordered.range.last + 1), ordered = true, number = number)
    }
    if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) return Block.ListItem(
        trimmed.drop(2),
        ordered = false,
        number = 0
    )
    return null
}
