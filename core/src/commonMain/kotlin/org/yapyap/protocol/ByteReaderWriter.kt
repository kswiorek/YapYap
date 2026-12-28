package org.yapyap.protocol

import kotlin.uuid.Uuid

internal class ByteReader(private val bytes: ByteArray) {
    /** Index of the next byte to read. */
    var position: Int = 0
        private set

    /** Bytes left after the current position. */
    val remaining: Int get() = bytes.size - position

    fun readByte(): Byte {
        require(position < bytes.size) { "Unexpected end of envelope" }
        return bytes[position++]
    }

    fun readUnsignedByte(): Int = readByte().toInt() and 0xff

    /** A byte that is 0 or 1. */
    fun readFlag(): Boolean = when (val flag = readByte().toInt()) {
        0 -> false
        1 -> true
        else -> throw IllegalArgumentException("Not a flag: $flag")
    }

    fun readBytes(size: Int): ByteArray {
        require(size >= 0) { "Size must be non-negative" }
        require(size <= bytes.size - position) { "Unexpected end of envelope" }
        val out = bytes.copyOfRange(position, position + size)
        position += size
        return out
    }

    fun readLong(): Long {
        var value = 0L
        repeat(8) {
            value = (value shl 8) or readUnsignedByte().toLong()
        }
        return value
    }

    fun readUuid(): Uuid {
        return Uuid.fromByteArray(readBytes(Uuid.SIZE_BYTES))
    }

    fun readMessageId(): MessageId = MessageId(readUuid())

    /**
     * Reads a count-prefixed list of message ids. The count is checked against [max] and against
     * the bytes actually left before anything is allocated, so a forged prefix is a decode error,
     * never an out-of-memory.
     */
    fun readMessageIdList(max: Int): List<MessageId> {
        val count = readCount(max, Uuid.SIZE_BYTES)
        return List(count) { readMessageId() }
    }

    /**
     * Reads an `Int` element count and validates it: non-negative, at most [max], and small enough
     * that [count] items of at least [minItemBytes] each still fit in the remaining bytes.
     */
    fun readCount(max: Int, minItemBytes: Int): Int {
        val count = readInt()
        require(count >= 0) { "count $count is negative" }
        require(count <= max) { "count $count exceeds max $max" }
        require(count <= remaining / minItemBytes) { "count $count exceeds the remaining bytes" }
        return count
    }

    fun readInt(): Int {
        var value = 0
        repeat(4) {
            value = (value shl 8) or readUnsignedByte()
        }
        return value
    }

    fun readShort(): Int {
        val high = readUnsignedByte()
        val low = readUnsignedByte()
        return (high shl 8) or low
    }

    fun readString(): String {
        val len = readShort()
        require(len != 0xffff) { "String cannot be null" }
        return readBytes(len).decodeToString()
    }

    /**
     * Bounded string read: the length prefix is checked against [maxBytes] before any
     * allocation, so an oversized name is rejected without allocating its bytes.
     */
    fun readBoundedString(maxBytes: Int): String {
        val len = readShort()
        require(len != 0xffff) { "String cannot be null" }
        require(len <= maxBytes) { "string of $len bytes exceeds max $maxBytes" }
        return readBytes(len).decodeToString()
    }

    fun readNullableUuid(): Uuid? {
        return when (val marker = readUnsignedByte()) {
            0 -> null
            1 -> Uuid.fromByteArray(readBytes(Uuid.SIZE_BYTES))
            else -> error("invalid nullable uuid marker: $marker")
        }
    }

    fun readNullableString(): String? {
        val len = readShort()
        if (len == 0xffff) return null
        return readBytes(len).decodeToString()
    }

    /**
     * Bounded nullable string read: the length prefix is checked before allocation.
     * A null marker (0xffff) stays null; otherwise [maxBytes] bounds the bytes.
     */
    fun readBoundedNullableString(maxBytes: Int): String? {
        val len = readShort()
        if (len == 0xffff) return null
        require(len <= maxBytes) { "string of $len bytes exceeds max $maxBytes" }
        return readBytes(len).decodeToString()
    }

    fun readPeerId(): PeerId {
        return PeerId(readString())
    }

    fun readByteArray(maxSize: Int = Int.MAX_VALUE): ByteArray {
        val len = readInt()
        require(len >= 0) { "Byte array length must be >= 0" }
        require(len <= maxSize) { "byte array size $len exceeds max $maxSize" }
        return readBytes(len)
    }

    /**
     * Exact 32-byte hash read: the length prefix is bounded before allocation, then the
     * content length is required to be exactly 32. Short hashes are rejected after at most
     * a 32-byte allocation.
     */
    fun readHash(): ByteArray {
        val bytes = readByteArray(maxSize = 32)
        require(bytes.size == 32) { "hash must be exactly 32 bytes but was ${bytes.size}" }
        return bytes
    }

    /** Reads a value written by [ByteWriter.writeNullable]: marker 0 is null, marker 1 is followed by the value. */
    fun <T : Any> readNullable(read: () -> T): T? =
        when (val marker = readUnsignedByte()) {
            0 -> null
            1 -> read()
            else -> error("invalid nullable marker: $marker")
        }

    fun readNullableByteArray(maxSize: Int = Int.MAX_VALUE): ByteArray? {
        return when (val marker = readUnsignedByte()) {
            0 -> null
            1 -> readByteArray(maxSize)
            else -> error("invalid nullable byte array marker: $marker")
        }
    }

    fun readMagic(expected: ByteArray) {
        require(expected.size == 4) { "magic must be 4 bytes" }
        repeat(4) { index ->
            val actual = readUnsignedByte()
            val expectedByte = expected[index].toInt() and 0xff
            require(actual == expectedByte) { "invalid magic" }
        }
    }

    fun requireFullyRead() {
        require(position == bytes.size) { "Envelope has trailing bytes" }
    }
}

internal class ByteWriter(initialCapacity: Int) {
    private var buffer = ByteArray(initialCapacity)
    private var size = 0

    fun writeByte(value: Int) {
        ensureCapacity(1)
        buffer[size++] = value.toByte()
    }

    /**
     * Byte-valued overload so wire enum values pass through without `.toInt()` noise
     * at every call site ([writeByte] with an `Int` stays for computed values —
     * shifts, masks, markers).
     */
    fun writeByte(value: Byte) {
        ensureCapacity(1)
        buffer[size++] = value
    }

    fun writeBytes(value: ByteArray) {
        ensureCapacity(value.size)
        value.copyInto(buffer, destinationOffset = size)
        size += value.size
    }

    fun writeLong(value: Long) {
        var shift = 56
        while (shift >= 0) {
            writeByte(((value ushr shift) and 0xff).toInt())
            shift -= 8
        }
    }

    fun writeUuid(value: Uuid) {
        writeBytes(value.toByteArray())   // raw 16 bytes, no length prefix
    }

    fun writeMessageId(value: MessageId) = writeUuid(value.value)

    fun writeInt(value: Int) {
        var shift = 24
        while (shift >= 0) {
            writeByte((value ushr shift) and 0xff)
            shift -= 8
        }
    }

    fun writeShort(value: Int) {
        writeByte((value ushr 8) and 0xff)
        writeByte(value and 0xff)
    }

    fun writeString(value: String) {
        val bytes = value.encodeToByteArray()
        require(bytes.size <= Short.MAX_VALUE) { "String exceeds max size" }
        writeShort(bytes.size)
        writeBytes(bytes)
    }

    fun writePeerId(value: PeerId) {
        writeString(value.id)
    }

    fun writeNullableUuid(value: Uuid?) {
        if (value == null) {
            writeByte(0)          // 0 = null
            return
        }
        writeByte(1)              // 1 = present
        writeBytes(value.toByteArray())
    }

    fun writeNullableString(value: String?) {
        if (value == null) {
            writeShort(0xffff)
            return
        }
        writeString(value)
    }

    fun writeByteArray(value: ByteArray, maxSize: Int = Int.MAX_VALUE) {
        require(value.size in 0..maxSize) { "byte array size ${value.size} exceeds max $maxSize" }
        writeInt(value.size)
        writeBytes(value)
    }

    /** Writes a 0 marker for null, otherwise a 1 marker followed by what [write] emits for the value. */
    fun <T : Any> writeNullable(value: T?, write: (T) -> Unit) {
        if (value == null) {
            writeByte(0)
        } else {
            writeByte(1)
            write(value)
        }
    }

    fun writeNullableByteArray(value: ByteArray?) {
        if (value == null) {
            writeByte(0)
            return
        }
        writeByte(1)
        writeByteArray(value)
    }

    fun writeMagic(value: ByteArray) {
        require(value.size == 4) { "magic must be 4 bytes" }
        writeBytes(value)
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    private fun ensureCapacity(extraBytes: Int) {
        val minCapacity = size + extraBytes
        if (minCapacity <= buffer.size) return

        var newSize = buffer.size * 2
        while (newSize < minCapacity) {
            newSize *= 2
        }
        buffer = buffer.copyOf(newSize)
    }
}

/** Decode bound for any frontier, parent or sync id list on the wire (tips, `prevIds`, known/missing ids). */
internal const val MAX_WIRE_ID_LIST: Int = 256

/** Decode bound for the byte count of one access bit string (`AccessBits`): 256 bits, of which few are known. */
internal const val MAX_ACCESS_BIT_BYTES: Int = 32

/** Decode bound for the per-room frontier entries of one PING. */
internal const val MAX_PING_ROOMS: Int = 1024

/** Decode bound for the watched accounts of one CallPresence. */
internal const val MAX_CALL_WATCHING: Int = 64

/** The smallest side of the frames a device may ask for in a call, in pixels: one block of a video codec. */
internal const val MIN_CALL_VIDEO_SIDE: Int = 16

/** Ringing calls one own-device state may name as declined. */
internal const val MAX_DECLINED_CALLS: Int = 64

/** Decode bound for the initial member list of a ROOM_CREATED event. */
internal const val MAX_ROOM_CREATED_MEMBERS: Int = 1024
