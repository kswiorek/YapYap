package org.yapyap.protocol

/**
 * The wire bit string of a room's access rights: bit `i` is bit `i mod 8` of byte `i / 8`. It keeps bits
 * this version does not know, so an event re-encodes unchanged, while [known] and [has] expose only the
 * bits of [AccessBit]. Held as normalized bytes (trailing zero bytes stripped), so equality ignores zero
 * padding and encoding always writes the shortest form.
 *
 * Wire form: a count byte (unsigned), then that many bytes; a count above [MAX_ACCESS_BIT_BYTES] fails.
 */
internal class AccessBits private constructor(private val bytes: ByteArray) {

    /** The bits of [AccessBit] that are set; unknown bits have no effect. */
    val known: Set<AccessBit> = AccessBit.entries.filterTo(LinkedHashSet()) { isSet(it.index) }

    fun has(bit: AccessBit): Boolean = bit in known

    fun encode(writer: ByteWriter) {
        writer.writeByte(bytes.size)
        writer.writeBytes(bytes)
    }

    /** Lowercase hex of the normalized bytes; the form of the `defaultBits` setting. */
    fun toHex(): String = bytes.joinToString("") {
        val value = it.toInt() and 0xff
        "${HEX_DIGITS[value shr 4]}${HEX_DIGITS[value and 0xf]}"
    }

    override fun equals(other: Any?): Boolean = other is AccessBits && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "AccessBits(${toHex()})"

    private fun isSet(index: Int): Boolean {
        val byteIndex = index / BITS_PER_BYTE
        return byteIndex < bytes.size && (bytes[byteIndex].toInt() shr (index % BITS_PER_BYTE)) and 1 != 0
    }

    companion object {
        private const val BITS_PER_BYTE = 8
        private const val HEX_DIGITS = "0123456789abcdef"

        fun of(bits: Set<AccessBit>): AccessBits {
            val raw = ByteArray((bits.maxOfOrNull { it.index } ?: 0) / BITS_PER_BYTE + 1)
            for (bit in bits) {
                val byteIndex = bit.index / BITS_PER_BYTE
                raw[byteIndex] = (raw[byteIndex].toInt() or (1 shl (bit.index % BITS_PER_BYTE))).toByte()
            }
            return normalized(raw)
        }

        fun decode(reader: ByteReader): AccessBits {
            val count = reader.readUnsignedByte()
            require(count <= MAX_ACCESS_BIT_BYTES) { "access bit string of $count bytes exceeds $MAX_ACCESS_BIT_BYTES" }
            return normalized(reader.readBytes(count))
        }

        /** The bits written as [value], or null when it is not an even-length hex string or exceeds the bound. */
        fun fromHex(value: String): AccessBits? {
            if (value.length % 2 != 0 || value.length / 2 > MAX_ACCESS_BIT_BYTES) return null
            val parsed = ByteArray(value.length / 2)
            for (i in parsed.indices) {
                val high = value[2 * i].digitToIntOrNull(16) ?: return null
                val low = value[2 * i + 1].digitToIntOrNull(16) ?: return null
                parsed[i] = ((high shl 4) or low).toByte()
            }
            return normalized(parsed)
        }

        private fun normalized(raw: ByteArray): AccessBits {
            var end = raw.size
            while (end > 0 && raw[end - 1].toInt() == 0) end--
            return AccessBits(raw.copyOf(end))
        }
    }
}
