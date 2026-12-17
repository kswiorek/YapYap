package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter

/**
 * One optional field of an extensible record: a tag and its value bytes. A record ends with its
 * extension block, so a field added later is a new tag rather than a new position: a reader keeps
 * the tags it does not know and writes them back unchanged.
 *
 * Wire form of a block: entry count (u16), then per entry its tag (u16), value length (u16) and
 * value. Tags are strictly ascending, which makes the encoding canonical: decoding and encoding
 * again gives the same bytes, so a signature over a record survives fields its reader does not know.
 */
public class WireExtension internal constructor(public val tag: Int, public val value: ByteArray) {
    init {
        require(tag in 0..MAX_U16) { "extension tag $tag out of range" }
        require(value.size <= MAX_U16) { "extension $tag value of ${value.size} bytes exceeds $MAX_U16" }
    }

    /** Bytes this entry takes in a block: tag, length and value. */
    internal val encodedSize: Int get() = ENTRY_OVERHEAD_BYTES + value.size

    override fun equals(other: Any?): Boolean =
        other is WireExtension && tag == other.tag && value.contentEquals(other.value)

    override fun hashCode(): Int = 31 * tag + value.contentHashCode()

    override fun toString(): String = "WireExtension(tag=$tag, ${value.size} bytes)"

    internal companion object {
        const val MAX_U16: Int = 0xffff

        /** An empty block: just its entry count. */
        const val EMPTY_BLOCK_BYTES: Int = 2

        const val ENTRY_OVERHEAD_BYTES: Int = 2 + 2
    }
}

internal object WireExtensions {
    /** Bytes a block holding [entries] takes. */
    fun encodedSize(entries: List<WireExtension>): Int =
        WireExtension.EMPTY_BLOCK_BYTES + entries.sumOf { it.encodedSize }

    /**
     * Writes [known] and [unknown] as one block in tag order. [known] are the fields this version
     * understands; [unknown] were read from a newer writer and go back unchanged. A tag must not
     * appear twice.
     */
    fun write(writer: ByteWriter, known: List<WireExtension>, unknown: List<WireExtension>) {
        val entries = (known + unknown).sortedBy { it.tag }
        require(entries.zipWithNext().all { (a, b) -> a.tag < b.tag }) { "duplicate extension tag" }
        require(entries.size <= WireExtension.MAX_U16) { "too many extensions" }
        writer.writeShort(entries.size)
        entries.forEach {
            writer.writeShort(it.tag)
            writer.writeShort(it.value.size)
            writer.writeBytes(it.value)
        }
    }

    /**
     * Reads a block. Every length is checked against the bytes left before anything is allocated,
     * and tags must be strictly ascending, so there is one encoding per set of fields.
     */
    fun read(reader: ByteReader): List<WireExtension> {
        val count = reader.readShort()
        require(count <= reader.remaining / WireExtension.ENTRY_OVERHEAD_BYTES) {
            "extension count $count exceeds the remaining bytes"
        }
        var previous = -1
        return List(count) {
            val tag = reader.readShort()
            require(tag > previous) { "extension tags must be strictly ascending" }
            previous = tag
            val length = reader.readShort()
            require(length <= reader.remaining) { "extension $tag of $length bytes exceeds the remaining bytes" }
            WireExtension(tag, reader.readBytes(length))
        }
    }

    /**
     * Writes the closing block of a record body, only when [known] and [unknown] hold an entry:
     * an empty block is not written, so a record without extensions keeps its earlier bytes.
     */
    fun writeTrailing(writer: ByteWriter, known: List<WireExtension>, unknown: List<WireExtension>) {
        if (known.isNotEmpty() || unknown.isNotEmpty()) write(writer, known, unknown)
    }

    /**
     * Reads the closing block of a record body. A body that ends here has no block; a present
     * block holds at least one entry, since an empty one is never written.
     */
    fun readTrailing(reader: ByteReader): List<WireExtension> {
        if (reader.remaining == 0) return emptyList()
        return read(reader).also { require(it.isNotEmpty()) { "an empty extension block is never written" } }
    }
}
