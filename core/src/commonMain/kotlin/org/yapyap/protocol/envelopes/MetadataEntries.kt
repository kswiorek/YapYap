package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MAX_MIME_TYPE_BYTES
import org.yapyap.protocol.MAX_MIME_TYPE_CHARS

/**
 * Shared vocabulary of account and space metadata: free-text [MetadataEntry] fields and [MediaEntry]
 * media references, carried by [GlobalEventPayload.UpdateAccountMetadata].
 *
 * Decoding checks framing only (counts against the bytes left, key length). Semantic shape (key
 * charset, duplicate keys, name bounds, null values in a whole replace) is judged by the folds through
 * [hasEntryShapeProblems] and [hasMediaShapeProblems]: a malformed but authentic event stays VERIFIED
 * and has no effect.
 */
internal object MetadataBounds {
    const val MAX_KEY_BYTES: Int = 64
    const val MAX_NAME_CHARS: Int = 64
    const val MAX_NAME_BYTES: Int = 256
    const val NAME_KEY: String = "name"
    const val AVATAR_KEY: String = "avatar"
    const val BACKGROUND_KEY: String = "bg"
    const val SPACE_ICON_KEY: String = "icon"
    const val SPACE_BANNER_KEY: String = "banner"
    val HOT_MEDIA_KEYS: Set<String> = setOf(AVATAR_KEY, BACKGROUND_KEY, SPACE_ICON_KEY, SPACE_BANNER_KEY)

    /** A metadata key: 1 to [MAX_KEY_BYTES] characters from `[a-z0-9._-]`, all ASCII, so chars are bytes. */
    val KEY_PATTERN: Regex = Regex("[a-z0-9._-]{1,$MAX_KEY_BYTES}")
}

/** One free-text field. [value] is null only in a diff that removes [key]; a whole replace forbids it. */
internal data class MetadataEntry(val key: String, val value: String?)

/**
 * A file that stands for a metadata value: [DagPayload.Attachment] without the file name. Its encoding
 * mirrors `Attachment` field for field, but it is a separate wire type with its own extension tags.
 */
internal data class MediaRef(
    val fileId: FileId,
    val mimeType: String,
    val totalBytes: Long,
    val pixelSize: DagPayload.PixelSize?,
    /** Fields from a newer writer that this version does not know, kept so the ref encodes back unchanged. */
    val unknownExtensions: List<WireExtension> = emptyList(),
) {
    init {
        require(mimeType.isNotBlank()) { "mimeType must not be blank" }
        require(mimeType.length <= MAX_MIME_TYPE_CHARS) { "mimeType exceeds $MAX_MIME_TYPE_CHARS chars" }
        require(mimeType.encodeToByteArray().size <= MAX_MIME_TYPE_BYTES) {
            "mimeType exceeds $MAX_MIME_TYPE_BYTES bytes"
        }
        require(totalBytes >= 0) { "totalBytes must be >= 0" }
        require(unknownExtensions.none { it.tag == TAG_PIXEL_SIZE }) { "unknown extension uses a known tag" }
    }

    fun encode(writer: ByteWriter) {
        writer.writeString(fileId.value)
        writer.writeString(mimeType)
        writer.writeLong(totalBytes)
        WireExtensions.write(writer, knownExtensions(), unknownExtensions)
    }

    private fun knownExtensions(): List<WireExtension> = listOfNotNull(
        pixelSize?.let {
            val writer = ByteWriter(PIXEL_SIZE_BYTES)
            writer.writeInt(it.width)
            writer.writeInt(it.height)
            WireExtension(TAG_PIXEL_SIZE, writer.toByteArray())
        },
    )

    companion object {
        const val TAG_PIXEL_SIZE: Int = 1
        private const val PIXEL_SIZE_BYTES = 8
        private const val FILE_ID_CHARS = 64

        fun decode(reader: ByteReader): MediaRef {
            val fileId = FileId(reader.readBoundedString(FILE_ID_CHARS))
            val mimeType = reader.readBoundedString(MAX_MIME_TYPE_BYTES)
            val totalBytes = reader.readLong()
            val extensions = WireExtensions.read(reader)
            val pixelSize = extensions.firstOrNull { it.tag == TAG_PIXEL_SIZE }?.let {
                require(it.value.size == PIXEL_SIZE_BYTES) { "pixel size must be $PIXEL_SIZE_BYTES bytes" }
                val size = ByteReader(it.value)
                DagPayload.PixelSize(size.readInt(), size.readInt())
            }
            return MediaRef(
                fileId = fileId,
                mimeType = mimeType,
                totalBytes = totalBytes,
                pixelSize = pixelSize,
                unknownExtensions = extensions.filter { it.tag != TAG_PIXEL_SIZE },
            )
        }
    }
}

/** One media key of an account or space. A null [ref] removes the key; a whole replace forbids it. */
internal data class MediaEntry(val key: String, val ref: MediaRef?)

/** Smallest encoded entry: an empty key (u16 length) and a null value (u16 marker). */
private const val MIN_ENTRY_BYTES = 2 + 2

/** Smallest encoded media entry: an empty key (u16 length) and an absent ref (one marker byte). */
private const val MIN_MEDIA_ENTRY_BYTES = 2 + 1

/** Writes a u16-counted list of entries: each key as a string, then the value as a nullable string. */
internal fun writeEntries(writer: ByteWriter, entries: List<MetadataEntry>) {
    require(entries.size <= WireExtension.MAX_U16) { "too many metadata entries" }
    writer.writeShort(entries.size)
    entries.forEach {
        writer.writeString(it.key)
        writer.writeNullableString(it.value)
    }
}

/**
 * Reads a u16-counted list of entries. The count is checked against the bytes left before anything is
 * allocated, and each key length against [MetadataBounds.MAX_KEY_BYTES].
 */
internal fun readEntries(reader: ByteReader): List<MetadataEntry> {
    val count = reader.readShort()
    require(count <= reader.remaining / MIN_ENTRY_BYTES) { "entry count $count exceeds the remaining bytes" }
    return List(count) {
        val key = reader.readBoundedString(MetadataBounds.MAX_KEY_BYTES)
        MetadataEntry(key, reader.readNullableString())
    }
}

/** Writes a u16-counted list of media entries: each key, then a presence byte and the ref when present. */
internal fun writeMedia(writer: ByteWriter, media: List<MediaEntry>) {
    require(media.size <= WireExtension.MAX_U16) { "too many media entries" }
    writer.writeShort(media.size)
    media.forEach {
        writer.writeString(it.key)
        val ref = it.ref
        writer.writeByte(if (ref == null) 0 else 1)
        ref?.encode(writer)
    }
}

/**
 * Reads a u16-counted list of media entries, bounded like [readEntries]: the count against the bytes
 * left, the key length against [MetadataBounds.MAX_KEY_BYTES].
 */
internal fun readMedia(reader: ByteReader): List<MediaEntry> {
    val count = reader.readShort()
    require(count <= reader.remaining / MIN_MEDIA_ENTRY_BYTES) { "media count $count exceeds the remaining bytes" }
    return List(count) {
        val key = reader.readBoundedString(MetadataBounds.MAX_KEY_BYTES)
        val ref = when (val marker = reader.readUnsignedByte()) {
            0 -> null
            1 -> MediaRef.decode(reader)
            else -> error("invalid media presence marker: $marker")
        }
        MediaEntry(key, ref)
    }
}

/**
 * True when these entries are not well-formed: a key outside [MetadataBounds.KEY_PATTERN], a key given
 * twice, a null value unless [allowNullValues] (a diff's removal), or a blank or over-bound name.
 */
internal fun List<MetadataEntry>.hasEntryShapeProblems(allowNullValues: Boolean): Boolean {
    if (map(MetadataEntry::key).toSet().size != size) return true
    return any { entry ->
        !MetadataBounds.KEY_PATTERN.matches(entry.key) ||
                (entry.value == null && !allowNullValues) ||
                (entry.key == MetadataBounds.NAME_KEY && entry.value != null && isBadName(entry.value))
    }
}

/** True when these media entries are not well-formed: a bad key, a key given twice, or a null ref unless [allowNullRefs]. */
internal fun List<MediaEntry>.hasMediaShapeProblems(allowNullRefs: Boolean): Boolean {
    if (map(MediaEntry::key).toSet().size != size) return true
    return any { entry ->
        !MetadataBounds.KEY_PATTERN.matches(entry.key) || (entry.ref == null && !allowNullRefs)
    }
}

private fun isBadName(name: String): Boolean =
    name.isBlank() ||
            name.length > MetadataBounds.MAX_NAME_CHARS ||
            name.encodeToByteArray().size > MetadataBounds.MAX_NAME_BYTES
