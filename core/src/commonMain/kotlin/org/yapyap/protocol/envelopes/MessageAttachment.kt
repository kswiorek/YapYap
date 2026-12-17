package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MAX_FILE_NAME_BYTES
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.MAX_MIME_TYPE_BYTES
import org.yapyap.protocol.MAX_MIME_TYPE_CHARS

/**
 * One file attached to a message: what the message itself says about it (design §3.1), never
 * local state. [mediaSize] is the size of an image or a video as shown, so a receiver can lay the
 * media out before it has the file. [unknownExtensions] are
 * fields from a newer writer, kept so the message encodes back unchanged.
 */
public data class MessageAttachment(
    val fileId: FileId,
    val fileName: String,
    val mimeType: String?,
    val totalBytes: Long,
    val mediaSize: MediaSize? = null,
    internal val unknownExtensions: List<WireExtension> = emptyList(),
) {
    init {
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        require(fileName.length <= MAX_FILE_NAME_CHARS) {
            "fileName exceeds $MAX_FILE_NAME_CHARS chars"
        }
        require(fileName.encodeToByteArray().size <= MAX_FILE_NAME_BYTES) {
            "fileName exceeds $MAX_FILE_NAME_BYTES bytes"
        }
        if (mimeType != null) {
            require(mimeType.isNotBlank()) { "mimeType must not be blank when present" }
            require(mimeType.length <= MAX_MIME_TYPE_CHARS) {
                "mimeType exceeds $MAX_MIME_TYPE_CHARS chars"
            }
            require(mimeType.encodeToByteArray().size <= MAX_MIME_TYPE_BYTES) {
                "mimeType exceeds $MAX_MIME_TYPE_BYTES bytes"
            }
        }
        require(totalBytes >= 0) { "totalBytes must be >= 0" }
        require(unknownExtensions.none { it.tag == TAG_PIXEL_SIZE }) { "unknown extension uses a known tag" }
    }

    internal fun encode(writer: ByteWriter) {
        writer.writeString(fileId.value)
        writer.writeString(fileName)
        writer.writeNullableString(mimeType)
        writer.writeLong(totalBytes)
        WireExtensions.write(writer, knownExtensions(mediaSize), unknownExtensions)
    }

    internal fun encodedSize(): Int =
        encodedSizeFor(fileName, mimeType, mediaSize != null) + unknownExtensions.sumOf { it.encodedSize }

    internal companion object {
        const val TAG_PIXEL_SIZE: Int = 1
        private const val PIXEL_SIZE_BYTES = 8

        /**
         * Smallest possible encoded attachment: fileId(2+64) + fileName(2+1) + null mime(2) +
         * totalBytes(8) + empty extension block(2).
         */
        const val MIN_ENCODED_BYTES: Int = (2 + 64) + (2 + 1) + 2 + 8 + WireExtension.EMPTY_BLOCK_BYTES

        /** Encoded size from the attachment's metadata; `fileId` is a fixed 64-char string. */
        fun encodedSizeFor(fileName: String, mimeType: String?, hasPixelSize: Boolean): Int =
            (2 + 64) +
                    (2 + fileName.encodeToByteArray().size) +
                    (mimeType?.let { 2 + it.encodeToByteArray().size } ?: 2) +
                    8 +
                    WireExtension.EMPTY_BLOCK_BYTES +
                    (if (hasPixelSize) WireExtension.ENTRY_OVERHEAD_BYTES + PIXEL_SIZE_BYTES else 0)

        private fun knownExtensions(mediaSize: MediaSize?): List<WireExtension> = listOfNotNull(
            mediaSize?.let {
                val writer = ByteWriter(PIXEL_SIZE_BYTES)
                writer.writeInt(it.width)
                writer.writeInt(it.height)
                WireExtension(TAG_PIXEL_SIZE, writer.toByteArray())
            },
        )

        fun decode(reader: ByteReader): MessageAttachment {
            // Length prefixes are bounded before allocation: oversized names are
            // rejected without allocating their bytes.
            val fileId = FileId(reader.readBoundedString(64))
            val fileName = reader.readBoundedString(MAX_FILE_NAME_BYTES)
            val mimeType = reader.readBoundedNullableString(MAX_MIME_TYPE_BYTES)
            val totalBytes = reader.readLong()
            val extensions = WireExtensions.read(reader)
            val mediaSize = extensions.firstOrNull { it.tag == TAG_PIXEL_SIZE }?.let {
                require(it.value.size == PIXEL_SIZE_BYTES) { "pixel size must be $PIXEL_SIZE_BYTES bytes" }
                val size = ByteReader(it.value)
                MediaSize(size.readInt(), size.readInt())
            }
            return MessageAttachment(
                fileId = fileId,
                fileName = fileName,
                mimeType = mimeType,
                totalBytes = totalBytes,
                mediaSize = mediaSize,
                unknownExtensions = extensions.filter { it.tag != TAG_PIXEL_SIZE },
            )
        }
    }
}