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
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The causal-history family: chat text, a room event, a global event, a reaction or a pin. Every node shares the
 * common header; [payloadType] is its own wire byte after the [FORMAT_VERSION] byte.
 *
 * Wire layout (docs/message-storage.md §2):
 * `family | formatVersion u8 | type | header | bodyVersion u8 | bodyLength u32 | body | signature`.
 * Any other format version fails decode. New nodes are written with body version [CURRENT_BODY_VERSION];
 * each node type decodes its body per body version.
 *
 * Delivery lifecycle and orphan flags are local DB concerns and are not on the wire.
 *
 * Equality: [Text], [GlobalEvent] and [RoomEvent] compare by their fields, never by wire bytes. The received
 * bytes a decoded node keeps (so it re-encodes to exactly what its author signed) are not part of
 * `equals`/`hashCode`, so a decoded node and a locally built node with the same fields are equal yet may
 * encode differently when the sender's writer carried something this decoder drops. Anything that must
 * act on wire truth (store, serve, relay, verify) uses [encode] and [signedBytes] of the node it holds,
 * never a field-equal twin. [Opaque] has no fields to compare beyond its header, so it compares its received bytes.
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

    /**
     * Encodes the node without its signature field, with the current codec (the append-time signing
     * input): everything before the signature, including the format byte, body version and body length.
     */
    fun encodeForAuthorSigning(): ByteArray

    /**
     * The bytes the author signature covers: for a decoded node, the received bytes before the
     * signature field, otherwise [encodeForAuthorSigning]. Verification always uses this.
     */
    fun signedBytes(): ByteArray

    /**
     * A copy carrying [signature], for nodes this device built (the append path). It starts a new
     * encoding: a decoded node's received bytes are not carried over, and [Opaque] is never re-signed
     * (it throws), because its signed bytes belong to a writer this device cannot reproduce.
     */
    fun withSignature(signature: ByteArray): DagPayload

    companion object {
        /** The layout version byte after the family byte; the header and the length-prefixed body are fixed by it. */
        const val FORMAT_VERSION: Int = 1

        /** The body version every new node is written with, and the only one this device reads. */
        const val CURRENT_BODY_VERSION: Int = 1

        /** Bytes the layout adds around the header and body: format version(1) + bodyVersion(1) + bodyLength(4). */
        const val LAYOUT_OVERHEAD_BYTES: Int = 1 + 1 + 4

        /**
         * A node this device cannot read becomes an [Opaque] node: an unknown body version of any
         * type, or an unknown type byte ([DagPayloadType.UNSUPPORTED]).
         */
        fun decode(bytes: ByteArray): DagPayload {
            val frame = DagFrame.read(bytes)
            return when (frame.type) {
                DagPayloadType.TEXT -> Text.decode(frame)
                DagPayloadType.GLOBAL_EVENT -> GlobalEvent.decode(frame)
                DagPayloadType.ROOM_EVENT -> RoomEvent.decode(frame)
                DagPayloadType.CALL -> Call.decode(frame)
                DagPayloadType.REACTION -> Reaction.decode(frame)
                DagPayloadType.PIN -> Pin.decode(frame)
                DagPayloadType.UNSUPPORTED -> Opaque.decode(frame)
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

        /** Set only by [decode]; deliberately outside the constructor so `copy` drops it. */
        private var received: ReceivedBytes? = null

        override fun withSignature(signature: ByteArray): Text = copy(authorSignature = signature)

        override fun encode(): ByteArray = received?.bytes?.copyOf() ?: encodeNode(bodyBytes(), withSignature = true)

        override fun signedBytes(): ByteArray = received?.signedBytes() ?: encodeForAuthorSigning()

        override fun encodeForAuthorSigning(): ByteArray = encodeNode(bodyBytes(), withSignature = false)

        /** Body version 1: text, attachments, extension block. */
        private fun bodyBytes(): ByteArray {
            val writer = ByteWriter(64 + text.length)
            writer.writeString(text)
            writer.writeInt(attachments.size)
            attachments.forEach { it.encode(writer) }
            WireExtensions.write(writer, knownExtensions(replyTo, threadRoot, threadName), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            const val TAG_REPLY_TO: Int = 1
            const val TAG_THREAD_ROOT: Int = 2
            const val TAG_THREAD_NAME: Int = 3
            private val KNOWN_TAGS = setOf(TAG_REPLY_TO, TAG_THREAD_ROOT, TAG_THREAD_NAME)
            private const val MESSAGE_ID_BYTES = 16

            /**
             * Generous reserve for the fixed [Text] header bytes added by [encode] around the
             * text content: family(1) + format marker(1) + type(1) + messageId(16) + roomId(16) +
             * accountId(2+n) + authorDeviceId(2+64) + prevIds(4+16*n) + createdAt(8) + body version(1) +
             * body length(4) + text length prefix(2) + attachment count(4) + empty extension
             * block(2) + authorSignature(1+4+64).
             * The variable `accountId` portion is the reason for the margin; the fixed
             * portion without attachments is ~129 bytes. Attachments and extension fields are
             * bounded by the frame budget ([extensionBytesFor]), not by this reserve.
             */
            const val ENCODED_HEADER_RESERVE_BYTES: Int = 512 + 4 + LAYOUT_OVERHEAD_BYTES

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

            internal fun decode(frame: DagFrame): DagPayload {
                if (!readsBodyVersion(frame.bodyVersion)) return Opaque.decode(frame)
                val body = readBodyV1(frame.body)
                val tail = frame.readTail()
                val byTag = body.extensions.associateBy { it.tag }
                val header = frame.header
                return Text(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    text = body.text,
                    attachments = body.attachments,
                    replyTo = byTag[TAG_REPLY_TO]?.messageId(),
                    threadRoot = byTag[TAG_THREAD_ROOT]?.messageId(),
                    threadName = byTag[TAG_THREAD_NAME]?.value?.decodeToString(),
                    unknownExtensions = body.extensions.filter { it.tag !in KNOWN_TAGS },
                    authorSignature = tail.signature,
                ).also { it.received = ReceivedBytes(frame.bytes, tail.signedLength) }
            }

            private class BodyV1(val text: String, val attachments: List<Attachment>, val extensions: List<WireExtension>)

            private fun readBodyV1(reader: ByteReader): BodyV1 {
                val text = reader.readString()
                val count = reader.readInt()
                require(count >= 0) { "attachment count $count is negative" }
                // Bound the list before allocating: every attachment has at least this many bytes.
                require(count <= reader.remaining / Attachment.MIN_ENCODED_BYTES) {
                    "attachment count $count exceeds the remaining frame"
                }
                val attachments = List(count) { Attachment.decode(reader) }
                return BodyV1(text, attachments, WireExtensions.read(reader))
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

    /**
     * A node whose body this device cannot read: an unknown body version of a known type, or an unknown
     * type ([DagPayloadType.UNSUPPORTED]). Its header is readable, so its content stays `VERIFIED` and
     * chainable: it is stored, verified, placed in the DAG, advertised and served like any other node.
     * [foldRelevant] says whether a fold may need the body: such a node gets the `UNSUPPORTED` verdict
     * from the engine / global fold instead of being ignored. Only a `TEXT` node shows the
     * "newer version" placeholder in the GUI.
     * It exists only decoded: [encode] and [signedBytes] are the received bytes, and it is never
     * re-signed ([withSignature] throws). Equality is received-bytes equality: unlike the field-equal
     * node types, its fields are only the readable header, so the bytes are the only complete identity it has.
     */
    class Opaque(
        override val messageId: MessageId,
        override val roomId: RoomId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        override val payloadType: DagPayloadType,
        val bodyVersion: Int,
        override val authorSignature: ByteArray?,
        receivedBytes: ByteArray,
        signedLength: Int,
    ) : DagPayload {
        /**
         * Whether the fold of this node's DAG may read the body. `TEXT`, `CALL` and `REACTION` content is never
         * read; `PIN` is read (the room fold reads pins). An event is read only in its own DAG (`GLOBAL_EVENT` in
         * GLOBAL, `ROOM_EVENT` in a room) — elsewhere it is judged by its header alone, as when readable; an
         * unknown type may be read anywhere.
         */
        val foldRelevant: Boolean
            get() = when (payloadType) {
                DagPayloadType.TEXT, DagPayloadType.CALL, DagPayloadType.REACTION -> false
                DagPayloadType.PIN -> true
                DagPayloadType.GLOBAL_EVENT -> roomId == RoomId.GLOBAL
                DagPayloadType.ROOM_EVENT -> roomId != RoomId.GLOBAL
                DagPayloadType.UNSUPPORTED -> true
            }

        private val received = ReceivedBytes(receivedBytes, signedLength)

        override fun encode(): ByteArray = received.bytes.copyOf()

        override fun signedBytes(): ByteArray = received.signedBytes()

        override fun encodeForAuthorSigning(): ByteArray = signedBytes()

        override fun withSignature(signature: ByteArray): DagPayload =
            throw UnsupportedOperationException("an opaque node is never re-signed")

        companion object {
            internal fun decode(frame: DagFrame): Opaque {
                frame.discardBody()
                val tail = frame.readTail()
                val header = frame.header
                return Opaque(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    payloadType = frame.type,
                    bodyVersion = frame.bodyVersion,
                    authorSignature = tail.signature,
                    receivedBytes = frame.bytes,
                    signedLength = tail.signedLength,
                )
            }
        }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Opaque && received.bytes.contentEquals(other.received.bytes))

        override fun hashCode(): Int = received.bytes.contentHashCode()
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

        /** Set only by [decode]; deliberately outside the constructor so `copy` drops it. */
        private var received: ReceivedBytes? = null

        override fun withSignature(signature: ByteArray): GlobalEvent = copy(authorSignature = signature)

        /** Decodes [eventBytes] into the typed control event (two-level dispatch). */
        fun decodeEvent(): GlobalEventPayload = GlobalEventPayload.decode(eventBytes)

        override fun encode(): ByteArray = received?.bytes?.copyOf() ?: encodeNode(eventBodyBytes(eventBytes), withSignature = true)

        override fun signedBytes(): ByteArray = received?.signedBytes() ?: encodeForAuthorSigning()

        override fun encodeForAuthorSigning(): ByteArray = encodeNode(eventBodyBytes(eventBytes), withSignature = false)

        companion object {
            internal fun decode(frame: DagFrame): DagPayload {
                if (!readsBodyVersion(frame.bodyVersion)) return Opaque.decode(frame)
                val eventBytes = readEventBody(frame)
                val tail = frame.readTail()
                val header = frame.header
                return GlobalEvent(
                    messageId = header.messageId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    eventBytes = eventBytes,
                    authorSignature = tail.signature,
                ).also { it.received = ReceivedBytes(frame.bytes, tail.signedLength) }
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

        /** Set only by [decode]; deliberately outside the constructor so `copy` drops it. */
        private var received: ReceivedBytes? = null

        override fun withSignature(signature: ByteArray): RoomEvent = copy(authorSignature = signature)

        /** Decodes [eventBytes] into the typed room event (two-level dispatch). */
        fun decodeEvent(): RoomEventPayload = RoomEventPayload.decode(eventBytes)

        override fun encode(): ByteArray = received?.bytes?.copyOf() ?: encodeNode(eventBodyBytes(eventBytes), withSignature = true)

        override fun signedBytes(): ByteArray = received?.signedBytes() ?: encodeForAuthorSigning()

        override fun encodeForAuthorSigning(): ByteArray = encodeNode(eventBodyBytes(eventBytes), withSignature = false)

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

            internal fun decode(frame: DagFrame): DagPayload {
                if (!readsBodyVersion(frame.bodyVersion)) return Opaque.decode(frame)
                val eventBytes = readEventBody(frame)
                val tail = frame.readTail()
                val header = frame.header
                return RoomEvent(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    eventBytes = eventBytes,
                    authorSignature = tail.signature,
                ).also { it.received = ReceivedBytes(frame.bytes, tail.signedLength) }
            }
        }
    }

    /**
     * A device's own join to / leave from the room's call; `boundary` means "first" for
     * JOINED (the writer saw nobody else in the call: it starts a new call) and "last" for
     * LEFT (the writer saw nobody else: the call ends here).
     */
    data class Call(
        override val messageId: MessageId,
        override val roomId: RoomId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        val change: CallChange,
        val boundary: Boolean,
        override val authorSignature: ByteArray? = null,
    ) : DagPayload {
        init {
            if (authorSignature != null) {
                require(authorSignature.isNotEmpty()) { "authorSignature must not be empty" }
            }
        }

        override val payloadType: DagPayloadType = DagPayloadType.CALL

        /** Set only by [decode]; deliberately outside the constructor so `copy` drops it. */
        private var received: ReceivedBytes? = null

        override fun withSignature(signature: ByteArray): Call = copy(authorSignature = signature)

        override fun encode(): ByteArray = received?.bytes?.copyOf() ?: encodeNode(callBodyBytes(), withSignature = true)

        override fun signedBytes(): ByteArray = received?.signedBytes() ?: encodeForAuthorSigning()

        override fun encodeForAuthorSigning(): ByteArray = encodeNode(callBodyBytes(), withSignature = false)

        private fun callBodyBytes(): ByteArray {
            val writer = ByteWriter(1)
            var flags = 0
            if (change == CallChange.LEFT) flags = flags or 0x01
            if (boundary) flags = flags or 0x02
            writer.writeByte(flags)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as Call

            if (createdAt != other.createdAt) return false
            if (messageId != other.messageId) return false
            if (roomId != other.roomId) return false
            if (senderAccountId != other.senderAccountId) return false
            if (authorDeviceId != other.authorDeviceId) return false
            if (prevIds != other.prevIds) return false
            if (change != other.change) return false
            if (boundary != other.boundary) return false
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
            result = 31 * result + change.hashCode()
            result = 31 * result + boundary.hashCode()
            result = 31 * result + (authorSignature?.contentHashCode() ?: 0)
            result = 31 * result + payloadType.hashCode()
            return result
        }

        companion object {
            internal fun decode(frame: DagFrame): DagPayload {
                if (!readsBodyVersion(frame.bodyVersion)) return Opaque.decode(frame)
                val flags = frame.body.readByte().toInt() and 0xFF
                require((flags and 0xFC) == 0) { "Unsupported CALL body flags $flags" }
                val change = if ((flags and 0x01) != 0) CallChange.LEFT else CallChange.JOINED
                val boundary = (flags and 0x02) != 0
                val tail = frame.readTail()
                val header = frame.header
                return Call(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    change = change,
                    boundary = boundary,
                    authorSignature = tail.signature,
                ).also { it.received = ReceivedBytes(frame.bytes, tail.signedLength) }
            }
        }
    }

    /**
     * One account's reaction [key] (an emoji today) on [target], added or removed by [op]. [target] is a display
     * hint exactly like [Text.replyTo]: it is never checked against the room, may not have arrived yet, and
     * creates no causal hold. [unknownExtensions] are kept verbatim so the node encodes back to its signed bytes.
     */
    data class Reaction(
        override val messageId: MessageId,
        override val roomId: RoomId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        val target: MessageId,
        val key: String,
        val op: MarkOp,
        val unknownExtensions: List<WireExtension> = emptyList(),
        override val authorSignature: ByteArray? = null,
    ) : DagPayload {
        init {
            if (authorSignature != null) {
                require(authorSignature.isNotEmpty()) { "authorSignature must not be empty" }
            }
            requireValidReactionKey(key)
        }

        override val payloadType: DagPayloadType = DagPayloadType.REACTION

        /** Set only by [decode]; deliberately outside the constructor so `copy` drops it. */
        private var received: ReceivedBytes? = null

        override fun withSignature(signature: ByteArray): Reaction = copy(authorSignature = signature)

        override fun encode(): ByteArray = received?.bytes?.copyOf() ?: encodeNode(bodyBytes(), withSignature = true)

        override fun signedBytes(): ByteArray = received?.signedBytes() ?: encodeForAuthorSigning()

        override fun encodeForAuthorSigning(): ByteArray = encodeNode(bodyBytes(), withSignature = false)

        /** Body version 1: target, key, op, extension block. */
        private fun bodyBytes(): ByteArray {
            val writer = ByteWriter(64 + key.length)
            writer.writeMessageId(target)
            writer.writeString(key)
            writer.writeByte(op.wireValue)
            WireExtensions.write(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as Reaction

            if (createdAt != other.createdAt) return false
            if (messageId != other.messageId) return false
            if (roomId != other.roomId) return false
            if (senderAccountId != other.senderAccountId) return false
            if (authorDeviceId != other.authorDeviceId) return false
            if (prevIds != other.prevIds) return false
            if (target != other.target) return false
            if (key != other.key) return false
            if (op != other.op) return false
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
            result = 31 * result + target.hashCode()
            result = 31 * result + key.hashCode()
            result = 31 * result + op.hashCode()
            result = 31 * result + unknownExtensions.hashCode()
            result = 31 * result + (authorSignature?.contentHashCode() ?: 0)
            result = 31 * result + payloadType.hashCode()
            return result
        }

        companion object {
            internal fun decode(frame: DagFrame): DagPayload {
                if (!readsBodyVersion(frame.bodyVersion)) return Opaque.decode(frame)
                val target = frame.body.readMessageId()
                val key = frame.body.readBoundedString(MAX_REACTION_KEY_BYTES)
                val op = MarkOp.fromWireValue(frame.body.readByte())
                val extensions = WireExtensions.read(frame.body)
                val tail = frame.readTail()
                val header = frame.header
                return Reaction(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    target = target,
                    key = key,
                    op = op,
                    unknownExtensions = extensions,
                    authorSignature = tail.signature,
                ).also { it.received = ReceivedBytes(frame.bytes, tail.signedLength) }
            }
        }
    }

    /**
     * An admin's pin or unpin of [target] (added or removed by [op]). Pins are an admin-gated room act, validated
     * by the room fold, so a reserved reaction key could never stand in for one. [target] is a display hint like
     * [Text.replyTo]: never checked against the room, may not have arrived yet, and creates no causal hold.
     */
    data class Pin(
        override val messageId: MessageId,
        override val roomId: RoomId,
        override val senderAccountId: AccountId,
        override val authorDeviceId: PeerId,
        override val prevIds: List<MessageId>,
        override val createdAt: Instant,
        val target: MessageId,
        val op: MarkOp,
        val unknownExtensions: List<WireExtension> = emptyList(),
        override val authorSignature: ByteArray? = null,
    ) : DagPayload {
        init {
            if (authorSignature != null) {
                require(authorSignature.isNotEmpty()) { "authorSignature must not be empty" }
            }
        }

        override val payloadType: DagPayloadType = DagPayloadType.PIN

        /** Set only by [decode]; deliberately outside the constructor so `copy` drops it. */
        private var received: ReceivedBytes? = null

        override fun withSignature(signature: ByteArray): Pin = copy(authorSignature = signature)

        override fun encode(): ByteArray = received?.bytes?.copyOf() ?: encodeNode(bodyBytes(), withSignature = true)

        override fun signedBytes(): ByteArray = received?.signedBytes() ?: encodeForAuthorSigning()

        override fun encodeForAuthorSigning(): ByteArray = encodeNode(bodyBytes(), withSignature = false)

        /** Body version 1: target, op, extension block. */
        private fun bodyBytes(): ByteArray {
            val writer = ByteWriter(32)
            writer.writeMessageId(target)
            writer.writeByte(op.wireValue)
            WireExtensions.write(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as Pin

            if (createdAt != other.createdAt) return false
            if (messageId != other.messageId) return false
            if (roomId != other.roomId) return false
            if (senderAccountId != other.senderAccountId) return false
            if (authorDeviceId != other.authorDeviceId) return false
            if (prevIds != other.prevIds) return false
            if (target != other.target) return false
            if (op != other.op) return false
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
            result = 31 * result + target.hashCode()
            result = 31 * result + op.hashCode()
            result = 31 * result + unknownExtensions.hashCode()
            result = 31 * result + (authorSignature?.contentHashCode() ?: 0)
            result = 31 * result + payloadType.hashCode()
            return result
        }

        companion object {
            internal fun decode(frame: DagFrame): DagPayload {
                if (!readsBodyVersion(frame.bodyVersion)) return Opaque.decode(frame)
                val target = frame.body.readMessageId()
                val op = MarkOp.fromWireValue(frame.body.readByte())
                val extensions = WireExtensions.read(frame.body)
                val tail = frame.readTail()
                val header = frame.header
                return Pin(
                    messageId = header.messageId,
                    roomId = header.roomId,
                    senderAccountId = header.senderAccountId,
                    authorDeviceId = header.authorDeviceId,
                    prevIds = header.prevIds,
                    createdAt = header.createdAt,
                    target = target,
                    op = op,
                    unknownExtensions = extensions,
                    authorSignature = tail.signature,
                ).also { it.received = ReceivedBytes(frame.bytes, tail.signedLength) }
            }
        }
    }
}

/** The exact bytes a [DagPayload] was decoded from, and how many of them precede the signature field. */
private class ReceivedBytes(bytes: ByteArray, private val signedLength: Int) {
    val bytes: ByteArray = bytes.copyOf()

    fun signedBytes(): ByteArray = bytes.copyOfRange(0, signedLength)
}

internal data class MessagePayloadHeader(
    val messageId: MessageId,
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val authorDeviceId: PeerId,
    val prevIds: List<MessageId>,
    val createdAt: Instant,
)

/** What follows a node's body: the author signature field and where it starts. */
internal class DagTail(val signature: ByteArray?, val signedLength: Int)

/**
 * A received DAG node split into its frozen header and its body. [body] is a reader bounded to exactly
 * the body's length prefix.
 */
internal class DagFrame private constructor(
    val bytes: ByteArray,
    val type: DagPayloadType,
    val header: MessagePayloadHeader,
    val bodyVersion: Int,
    private val reader: ByteReader,
    val body: ByteReader,
) {
    /** Skips a body this device cannot read. */
    fun discardBody() {
        body.readBytes(body.remaining)
    }

    /** Requires the body to be fully consumed, then reads the signature field; nothing may follow it. */
    fun readTail(): DagTail {
        body.requireFullyRead()
        val signedLength = reader.position
        val signature = reader.readNullableByteArray()
        reader.requireFullyRead()
        return DagTail(signature, signedLength)
    }

    companion object {
        fun read(bytes: ByteArray): DagFrame {
            val reader = ByteReader(bytes)
            require(MessagePayloadFamily.fromWireValue(reader.readByte()) == MessagePayloadFamily.DAG) {
                "Expected DAG payload family"
            }
            val formatVersion = reader.readUnsignedByte()
            require(formatVersion == DagPayload.FORMAT_VERSION) { "Unsupported DAG format version $formatVersion" }
            val type = DagPayloadType.fromWireValue(reader.readByte())
            val header = MessagePayloadHeader(
                messageId = reader.readMessageId(),
                roomId = RoomId(reader.readUuid()),
                senderAccountId = AccountId(reader.readString()),
                authorDeviceId = reader.readPeerId(),
                prevIds = reader.readMessageIdList(MAX_WIRE_ID_LIST),
                createdAt = Instant.fromEpochSeconds(reader.readLong()),
            )
            val bodyVersion = reader.readUnsignedByte()
            require(bodyVersion >= DagPayload.CURRENT_BODY_VERSION) { "Unsupported DAG body version $bodyVersion" }
            val bodyLength = reader.readInt()
            require(bodyLength in 0..reader.remaining) { "DAG body length $bodyLength exceeds the remaining frame" }
            return DagFrame(bytes, type, header, bodyVersion, reader, ByteReader(reader.readBytes(bodyLength)))
        }
    }
}

/** Event body version 1: the event bytes. */
private fun eventBodyBytes(eventBytes: ByteArray): ByteArray {
    val writer = ByteWriter(4 + eventBytes.size)
    writer.writeByteArray(eventBytes)
    return writer.toByteArray()
}

/** Body versions this device reads; any other makes the node an [DagPayload.Opaque]. */
private fun readsBodyVersion(version: Int): Boolean = version == DagPayload.CURRENT_BODY_VERSION

/** Reads an event node's body (body version 1). */
private fun readEventBody(frame: DagFrame): ByteArray = frame.body.readByteArray()

/**
 * Writes this node with the current format and body version: everything up to the signature field,
 * then the signature field when [withSignature].
 */
private fun DagPayload.encodeNode(body: ByteArray, withSignature: Boolean): ByteArray {
    val writer = ByteWriter(128 + body.size + (authorSignature?.size ?: 4))
    writer.writeByte(family.wireValue.toInt())
    writer.writeByte(DagPayload.FORMAT_VERSION)
    writer.writeByte(payloadType.wireValue.toInt())
    writer.writeMessageId(messageId)
    writer.writeUuid(roomId.value)
    writer.writeString(senderAccountId.id)
    writer.writePeerId(authorDeviceId)
    writer.writeInt(prevIds.size)
    prevIds.forEach { writer.writeMessageId(it) }
    writer.writeLong(createdAt.epochSeconds)
    writer.writeByte(DagPayload.CURRENT_BODY_VERSION)
    writer.writeByteArray(body)
    if (withSignature) writer.writeNullableByteArray(authorSignature)
    return writer.toByteArray()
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

/** The message a reaction or pin node marks; null for every other payload. */
internal val DagPayload.markTarget: MessageId?
    get() = when (this) {
        is DagPayload.Reaction -> target
        is DagPayload.Pin -> target
        is DagPayload.Text,
        is DagPayload.Opaque,
        is DagPayload.Call,
        is DagPayload.GlobalEvent,
        is DagPayload.RoomEvent -> null
    }
