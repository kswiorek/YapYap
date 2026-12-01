package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MAX_FILE_NAME_BYTES
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.MAX_MIME_TYPE_BYTES
import org.yapyap.protocol.MAX_MIME_TYPE_CHARS
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The causal-history family: chat text, a room event or a global event. Every node shares the
 * common header; [payloadType] is its own second wire byte after the family byte.
 *
 * [decode] reads the family and node-type bytes, then runs that node type's own decode.
 *
 * Delivery lifecycle and orphan flags are local DB concerns and are not on the wire.
 */
internal sealed interface DagPayload : MessagePayload {
    override val family: MessagePayloadFamily get() = MessagePayloadFamily.DAG
    override val contentId: Uuid get() = messageId.value

    val messageId: MessageId
    val roomId: RoomId
    val senderAccountId: AccountId
    val authorDeviceId: PeerId

    /**
     * Causal parents of this message. Empty for the DAG root (genesis) only; every other
     * message references the room's chainable frontier at append time.
     */
    val prevIds: List<MessageId>

    /**
     * Sender's wall-clock composition time, set once by
     * [org.yapyap.orchestrator.dag.DagEngine.append] at send time and carried on the wire
     * unchanged. Distinct from [BinaryEnvelope.createdAt] (transport-level, set at envelope
     * assembly). Used as the primary GUI display-order key.
     */
    val createdAt: Instant
    val payloadType: DagPayloadType
    val authorSignature: ByteArray?

    fun encodeForAuthorSigning(): ByteArray

    fun withSignature(signature: ByteArray): DagPayload

    companion object {
        /** Reads the family and node-type bytes, then runs the node type's own decode. */
        fun decode(bytes: ByteArray): DagPayload {
            val reader = ByteReader(bytes)
            require(MessagePayloadFamily.fromWireValue(reader.readByte()) == MessagePayloadFamily.DAG) {
                "Expected DAG payload family"
            }
            return when (DagPayloadType.fromWireValue(reader.readByte())) {
                DagPayloadType.TEXT -> Text.decode(bytes)
                DagPayloadType.GLOBAL_EVENT -> GlobalEvent.decode(bytes)
                DagPayloadType.ROOM_EVENT -> RoomEvent.decode(bytes)
            }
        }
    }

    /**
     * A chat message: its text, its attachments, and optional fields in its extension block
     * ([WireExtensions]). [replyTo] quotes another message; [threadRoot] places the message in the
     * thread started from that message, and [threadName] names the thread (set by the message
     * that starts it). All three are display hints: they are not checked against the room, and
     * the referenced message may not have arrived yet. [unknownExtensions] are fields from a newer
     * writer, kept so the message encodes back to the bytes its author signed.
     */
    data class Text(
        override val messageId: MessageId,
        override val roomId: RoomId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        val text: String,
        val attachments: List<Attachment> = emptyList(),
        val replyTo: MessageId? = null,
        val threadRoot: MessageId? = null,
        val threadName: String? = null,
        val unknownExtensions: List<WireExtension> = emptyList(),
        override val authorSignature: ByteArray? = null,
    ) : DagPayload {
        init {
            if (authorSignature != null) {
                require(authorSignature.isNotEmpty()) { "authorSignature must not be empty" }
            }
            requireValidThreadName(threadName)
            require(threadName == null || threadRoot != null) { "threadName needs a threadRoot" }
            require(unknownExtensions.none { it.tag in KNOWN_TAGS }) { "unknown extension uses a known tag" }
        }

        override val payloadType: DagPayloadType = DagPayloadType.TEXT

        override fun withSignature(signature: ByteArray): Text = copy(authorSignature = signature)

        override fun encode(): ByteArray {
            val writer = ByteWriter(256 + text.length + (authorSignature?.size ?: 4))
            writeBody(writer)
            writer.writeNullableByteArray(authorSignature)
            return writer.toByteArray()
        }

        override fun encodeForAuthorSigning(): ByteArray {
            val writer = ByteWriter(256 + text.length)
            writeBody(writer)
            return writer.toByteArray()
        }

        private fun writeBody(writer: ByteWriter) {
            writeCommonHeader(writer)
            writer.writeString(text)
            writer.writeInt(attachments.size)
            attachments.forEach { it.encode(writer) }
            WireExtensions.write(writer, knownExtensions(replyTo, threadRoot, threadName), unknownExtensions)
        }

        companion object {
            const val TAG_REPLY_TO: Int = 1
            const val TAG_THREAD_ROOT: Int = 2
            const val TAG_THREAD_NAME: Int = 3
            private val KNOWN_TAGS = setOf(TAG_REPLY_TO, TAG_THREAD_ROOT, TAG_THREAD_NAME)
            private const val MESSAGE_ID_BYTES = 16

            /**
             * Generous reserve for the fixed [Text] header bytes added by [encode] around the
             * text content: family(1) + type(1) + messageId(16) + roomId(16) + accountId(2+n)
             * + authorDeviceId(2+64) + prevIds(4+16*n) + createdAt(8) + text length
             * prefix(2) + attachment count(4) + empty extension block(2) + authorSignature(1+4+64).
             * The variable `accountId` portion is the reason for the margin; the fixed
             * portion without attachments is ~129 bytes. Attachments and extension fields are
             * bounded by the frame budget ([extensionBytesFor]), not by this reserve.
             */
            const val ENCODED_HEADER_RESERVE_BYTES: Int = 512 + 4

            /** Bytes the extension fields add beyond the empty block in [ENCODED_HEADER_RESERVE_BYTES]. */
            fun extensionBytesFor(replyTo: MessageId?, threadRoot: MessageId?, threadName: String?): Int =
                knownExtensions(replyTo, threadRoot, threadName).sumOf { it.encodedSize }

            private fun knownExtensions(
                replyTo: MessageId?,
                threadRoot: MessageId?,
                threadName: String?,
            ): List<WireExtension> = listOfNotNull(
                replyTo?.let { WireExtension(TAG_REPLY_TO, it.value.toByteArray()) },
                threadRoot?.let { WireExtension(TAG_THREAD_ROOT, it.value.toByteArray()) },
                threadName?.let { WireExtension(TAG_THREAD_NAME, it.encodeToByteArray()) },
            )

            private fun WireExtension.messageId(): MessageId {
                require(value.size == MESSAGE_ID_BYTES) { "extension $tag must hold a message id" }
                return MessageId(Uuid.fromByteArray(value))
            }

            fun decode(bytes: ByteArray): Text {
                val reader = ByteReader(bytes)
                val header = readCommonHeader(reader, DagPayloadType.TEXT)
                val text = reader.readString()
                val count = reader.readInt()
                require(count >= 0) { "attachment count $count is negative" }
                // Bound the list before allocating: every attachment has at least this many bytes.
                require(count <= reader.remaining / Attachment.MIN_ENCODED_BYTES) {
                    "attachment count $count exceeds the remaining frame"
                }
                val attachments = List(count) { Attachment.decode(reader) }
                val extensions = WireExtensions.read(reader)
                val authorSignature = reader.readNullableByteArray()
                reader.requireFullyRead()
                val byTag = extensions.associateBy { it.tag }
                return Text(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    text = text,
                    attachments = attachments,
                    replyTo = byTag[TAG_REPLY_TO]?.messageId(),
                    threadRoot = byTag[TAG_THREAD_ROOT]?.messageId(),
                    threadName = byTag[TAG_THREAD_NAME]?.value?.decodeToString(),
                    unknownExtensions = extensions.filter { it.tag !in KNOWN_TAGS },
                    authorSignature = authorSignature,
                )
            }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as Text

            if (createdAt != other.createdAt) return false
            if (messageId != other.messageId) return false
            if (roomId != other.roomId) return false
            if (senderAccountId != other.senderAccountId) return false
            if (authorDeviceId != other.authorDeviceId) return false
            if (prevIds != other.prevIds) return false
            if (text != other.text) return false
            if (attachments != other.attachments) return false
            if (replyTo != other.replyTo) return false
            if (threadRoot != other.threadRoot) return false
            if (threadName != other.threadName) return false
            if (unknownExtensions != other.unknownExtensions) return false
            if (!authorSignature.contentEquals(other.authorSignature)) return false
            if (payloadType != other.payloadType) return false

            return true
        }

        override fun hashCode(): Int {
            var result = createdAt.hashCode()
            result = 31 * result + messageId.hashCode()
            result = 31 * result + roomId.hashCode()
            result = 31 * result + senderAccountId.hashCode()
            result = 31 * result + authorDeviceId.hashCode()
            result = 31 * result + prevIds.hashCode()
            result = 31 * result + text.hashCode()
            result = 31 * result + attachments.hashCode()
            result = 31 * result + (replyTo?.hashCode() ?: 0)
            result = 31 * result + (threadRoot?.hashCode() ?: 0)
            result = 31 * result + (threadName?.hashCode() ?: 0)
            result = 31 * result + unknownExtensions.hashCode()
            result = 31 * result + (authorSignature?.contentHashCode() ?: 0)
            result = 31 * result + payloadType.hashCode()
            return result
        }
    }

    /** A picture's width and height in pixels as shown (a rotated video's are already swapped). */
    data class PixelSize(val width: Int, val height: Int) {
        init {
            require(width in 1..MAX_PIXEL_EDGE && height in 1..MAX_PIXEL_EDGE) { "pixel size ${width}x$height out of range" }
        }

        companion object {
            const val MAX_PIXEL_EDGE: Int = 1_000_000
        }
    }

    /**
     * One file attached to a message, then its extension block: [pixelSize] for an image or a
     * video, so a receiver can lay the media out before it has the file. [unknownExtensions] are
     * fields from a newer writer, kept so the message encodes back unchanged.
     */
    data class Attachment(
        val fileId: FileId,
        val fileName: String,
        val mimeType: String?,
        val totalBytes: Long,
        val pixelSize: PixelSize? = null,
        val unknownExtensions: List<WireExtension> = emptyList(),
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

        fun encode(writer: ByteWriter) {
            writer.writeString(fileId.value)
            writer.writeString(fileName)
            writer.writeNullableString(mimeType)
            writer.writeLong(totalBytes)
            WireExtensions.write(writer, knownExtensions(pixelSize), unknownExtensions)
        }

        fun encodedSize(): Int =
            encodedSizeFor(fileName, mimeType, pixelSize != null) + unknownExtensions.sumOf { it.encodedSize }

        companion object {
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

            private fun knownExtensions(pixelSize: PixelSize?): List<WireExtension> = listOfNotNull(
                pixelSize?.let {
                    val writer = ByteWriter(PIXEL_SIZE_BYTES)
                    writer.writeInt(it.width)
                    writer.writeInt(it.height)
                    WireExtension(TAG_PIXEL_SIZE, writer.toByteArray())
                },
            )

            fun decode(reader: ByteReader): Attachment {
                // Length prefixes are bounded before allocation: oversized names are
                // rejected without allocating their bytes.
                val fileId = FileId(reader.readBoundedString(64))
                val fileName = reader.readBoundedString(MAX_FILE_NAME_BYTES)
                val mimeType = reader.readBoundedNullableString(MAX_MIME_TYPE_BYTES)
                val totalBytes = reader.readLong()
                val extensions = WireExtensions.read(reader)
                val pixelSize = extensions.firstOrNull { it.tag == TAG_PIXEL_SIZE }?.let {
                    require(it.value.size == PIXEL_SIZE_BYTES) { "pixel size must be $PIXEL_SIZE_BYTES bytes" }
                    val size = ByteReader(it.value)
                    PixelSize(size.readInt(), size.readInt())
                }
                return Attachment(
                    fileId = fileId,
                    fileName = fileName,
                    mimeType = mimeType,
                    totalBytes = totalBytes,
                    pixelSize = pixelSize,
                    unknownExtensions = extensions.filter { it.tag != TAG_PIXEL_SIZE },
                )
            }
        }
    }

    data class GlobalEvent(
        override val messageId: MessageId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        val eventBytes: ByteArray,
        override val authorSignature: ByteArray? = null,
    ) : DagPayload {
        override val roomId = RoomId.GLOBAL

        init {
            if (authorSignature != null) {
                require(authorSignature.isNotEmpty()) { "authorSignature must not be empty" }
            }
        }

        override val payloadType: DagPayloadType = DagPayloadType.GLOBAL_EVENT

        override fun withSignature(signature: ByteArray): GlobalEvent = copy(authorSignature = signature)

        /** Decodes [eventBytes] into the typed control event (two-level dispatch). */
        fun decodeEvent(): GlobalEventPayload = GlobalEventPayload.decode(eventBytes)

        override fun encode(): ByteArray {
            val writer = ByteWriter(256 + eventBytes.size + (authorSignature?.size ?: 4))
            writeCommonHeader(writer)
            writer.writeByteArray(eventBytes)
            writer.writeNullableByteArray(authorSignature)
            return writer.toByteArray()
        }

        override fun encodeForAuthorSigning(): ByteArray {
            val writer = ByteWriter(256 + eventBytes.size)
            writeCommonHeader(writer)
            writer.writeByteArray(eventBytes)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): GlobalEvent {
                val reader = ByteReader(bytes)
                val header = readCommonHeader(reader, DagPayloadType.GLOBAL_EVENT)
                val eventBytes = reader.readByteArray()
                val authorSignature = reader.readNullableByteArray()
                reader.requireFullyRead()
                return GlobalEvent(
                    messageId = header.messageId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    eventBytes = eventBytes,
                    authorSignature = authorSignature,
                )
            }
        }
    }

    /**
     * Room-DAG node: chat-room messages live here, with their real [roomId]
     * (unlike [GlobalEvent], which pins [RoomId.GLOBAL]). `ROOM_EVENT` payloads
     * carry [eventBytes] exactly like `GLOBAL_EVENT` does; `TEXT` nodes share
     * the same header and authorship layer.
     */
    data class RoomEvent(
        override val messageId: MessageId,
        override val roomId: RoomId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        val eventBytes: ByteArray,
        override val authorSignature: ByteArray? = null,
    ) : DagPayload {
        init {
            if (authorSignature != null) {
                require(authorSignature.isNotEmpty()) { "authorSignature must not be empty" }
            }
        }

        override val payloadType: DagPayloadType = DagPayloadType.ROOM_EVENT

        override fun withSignature(signature: ByteArray): RoomEvent = copy(authorSignature = signature)

        /** Decodes [eventBytes] into the typed room event (two-level dispatch). */
        fun decodeEvent(): RoomEventPayload = RoomEventPayload.decode(eventBytes)

        override fun encode(): ByteArray {
            val writer = ByteWriter(256 + eventBytes.size + (authorSignature?.size ?: 4))
            writeCommonHeader(writer)
            writer.writeByteArray(eventBytes)
            writer.writeNullableByteArray(authorSignature)
            return writer.toByteArray()
        }

        override fun encodeForAuthorSigning(): ByteArray {
            val writer = ByteWriter(256 + eventBytes.size)
            writeCommonHeader(writer)
            writer.writeByteArray(eventBytes)
            return writer.toByteArray()
        }

        /** Verify path: the bytes whose hash this node's [roomId] must be, if it is a room genesis. */
        fun genesisDerivationBytes(): ByteArray =
            derivationBytes(
                genesisMessageId = messageId,
                senderAccountId = senderAccountId,
                authorDeviceId = authorDeviceId,
                createdAt = createdAt,
                eventBytes = eventBytes,
            )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as RoomEvent

            if (createdAt != other.createdAt) return false
            if (messageId != other.messageId) return false
            if (roomId != other.roomId) return false
            if (senderAccountId != other.senderAccountId) return false
            if (authorDeviceId != other.authorDeviceId) return false
            if (prevIds != other.prevIds) return false
            if (!eventBytes.contentEquals(other.eventBytes)) return false
            if (!authorSignature.contentEquals(other.authorSignature)) return false
            if (payloadType != other.payloadType) return false

            return true
        }

        override fun hashCode(): Int {
            var result = createdAt.hashCode()
            result = 31 * result + messageId.hashCode()
            result = 31 * result + roomId.hashCode()
            result = 31 * result + senderAccountId.hashCode()
            result = 31 * result + authorDeviceId.hashCode()
            result = 31 * result + prevIds.hashCode()
            result = 31 * result + eventBytes.contentHashCode()
            result = 31 * result + (authorSignature?.contentHashCode() ?: 0)
            result = 31 * result + payloadType.hashCode()
            return result
        }

        companion object {
            val ROOM_ID_DOMAIN: ByteArray =
                "YapYapRoomIdV1".encodeToByteArray()

            /**
             * The canonical input of a self-certifying room id (hashed by the DAG's room-id
             * derivation). Append path: pure input assembly, no instance needed.
             * Covers every genesis field that can differ while keeping the same
             * `genesisMessageId`, so an id-reuse forgery with different
             * content/author/timestamp derives a *different* room (ghost),
             * never a fork of the honest room. Excludes `roomId` and
             * `authorSignature` (signature covers `roomId` — hashing either
             * would be circular). `prevIds` is always `[]` by the structural
             * rule and needs no encoding.
             */
            fun derivationBytes(
                genesisMessageId: MessageId,
                senderAccountId: AccountId,
                authorDeviceId: PeerId,
                createdAt: Instant,
                eventBytes: ByteArray,
            ): ByteArray {
                require(eventBytes.isNotEmpty()) { "eventBytes must not be empty" }
                val writer = ByteWriter(
                    ROOM_ID_DOMAIN.size + 16 + 2 +
                            senderAccountId.id.length + 2 +
                            authorDeviceId.id.length + 8 + 4 + eventBytes.size,
                )
                writer.writeBytes(ROOM_ID_DOMAIN)
                writer.writeMessageId(genesisMessageId)
                writer.writeString(senderAccountId.id)
                writer.writePeerId(authorDeviceId)
                writer.writeLong(createdAt.epochSeconds)
                writer.writeByteArray(eventBytes)
                return writer.toByteArray()
            }

            fun decode(bytes: ByteArray): RoomEvent {
                val reader = ByteReader(bytes)
                val header = readCommonHeader(reader, DagPayloadType.ROOM_EVENT)
                val eventBytes = reader.readByteArray()
                val authorSignature = reader.readNullableByteArray()
                reader.requireFullyRead()
                return RoomEvent(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    eventBytes = eventBytes,
                    authorSignature = authorSignature,
                )
            }
        }
    }
}

private data class MessagePayloadHeader(
    val messageId: MessageId,
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val authorDeviceId: PeerId,
    val prevIds: List<MessageId>,
    val createdAt: Instant,
)

private fun DagPayload.writeCommonHeader(writer: ByteWriter) {
    writer.writeByte(family.wireValue.toInt())
    writer.writeByte(payloadType.wireValue.toInt())
    writer.writeMessageId(messageId)
    writer.writeUuid(roomId.value)
    writer.writeString(senderAccountId.id)
    writer.writePeerId(authorDeviceId)
    writer.writeInt(prevIds.size)
    prevIds.forEach { writer.writeMessageId(it) }
    writer.writeLong(createdAt.epochSeconds)
}

private fun readCommonHeader(reader: ByteReader, expected: DagPayloadType): MessagePayloadHeader {
    require(MessagePayloadFamily.fromWireValue(reader.readByte()) == MessagePayloadFamily.DAG) {
        "Expected DAG payload family"
    }
    require(DagPayloadType.fromWireValue(reader.readByte()) == expected) {
        "Expected ${expected.name} payload type"
    }
    return MessagePayloadHeader(
        messageId = reader.readMessageId(),
        roomId = RoomId(reader.readUuid()),
        senderAccountId = AccountId(reader.readString()),
        authorDeviceId = reader.readPeerId(),
        prevIds = List(reader.readInt()) { reader.readMessageId() },
        createdAt = Instant.fromEpochSeconds(reader.readLong()),
    )
}

/** Thread name bounds (protocol constants): a short title, never the message itself. */
internal const val MAX_THREAD_NAME_CHARS: Int = 100
internal const val MAX_THREAD_NAME_BYTES: Int = 400

private fun requireValidThreadName(name: String?) {
    if (name == null) return
    require(name.isNotBlank()) { "threadName must not be blank" }
    require(name.length <= MAX_THREAD_NAME_CHARS) { "threadName exceeds $MAX_THREAD_NAME_CHARS chars" }
    require(name.encodeToByteArray().size <= MAX_THREAD_NAME_BYTES) { "threadName exceeds $MAX_THREAD_NAME_BYTES bytes" }
}
