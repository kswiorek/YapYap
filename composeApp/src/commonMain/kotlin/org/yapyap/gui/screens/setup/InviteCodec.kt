package org.yapyap.gui.screens.setup

/**
 * Invite transfer codec: the invite's serialized bytes keep their exact structure (`Invite.encode` / `decode`);
 * only the text carried by the QR (and copied to the clipboard) changes. The bytes are compressed with raw
 * DEFLATE (fixed Huffman) and then written in RFC 4648 base32 with a `Y1` prefix. Base32's upper-case +
 * digits alphabet is QR alphanumeric mode, which packs 5.5 bits per character instead of 8, so the compressed
 * invite makes a smaller, less dense QR code than the old raw base64 text. Legacy base64 invite codes still
 * decode (their bytes always start `02 01`, i.e. `AgE` in base64).
 */
internal object InviteCodec {
    private const val PREFIX = "Y1"

    fun encode(inviteBytes: ByteArray): String =
        PREFIX + InviteBase32.encode(InviteDeflate.compress(inviteBytes))

    /** Decodes a pasted/scanned invite code; null when the text is not a valid code (base32 or legacy base64). */
    fun decode(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) return null
        if (clean.startsWith(PREFIX)) {
            val compressed = InviteBase32.decode(clean.substring(PREFIX.length)) ?: return null
            return try {
                InviteDeflate.decompress(compressed)
            } catch (_: RuntimeException) {
                null
            }
        }
        return Base64Encoder.decode(clean)
    }
}

/** Raw DEFLATE with one fixed-Huffman block (RFC 1951), enough for the small, high-entropy invite payload. */
internal object InviteDeflate {
    private val LENGTH_BASE = intArrayOf(
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
    )
    private val LENGTH_EXTRA = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
    )
    private val DISTANCE_BASE = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073,
        4097, 6145, 8193, 12289, 16385, 24577,
    )
    private val DISTANCE_EXTRA = intArrayOf(
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
    )
    private const val WINDOW_SIZE = 32 * 1024
    private const val MAX_MATCH = 258
    private const val HASH_CANDIDATES = 64
    private const val MAX_DECOMPRESSED_BYTES = 16 * 1024

    fun compress(input: ByteArray): ByteArray {
        val writer = BitWriter()
        writer.writeBits(1, 1) // BFINAL
        writer.writeBits(1, 2) // BTYPE = fixed Huffman (01)
        val history = HashMap<Int, MutableList<Int>>()
        var position = 0
        while (position < input.size) {
            var bestLength = 0
            var bestDistance = 0
            if (position + 2 < input.size) {
                val candidates = history[hash(input, position)]
                if (candidates != null) {
                    val maxLength = minOf(MAX_MATCH, input.size - position)
                    for (index in candidates.indices.reversed().take(HASH_CANDIDATES)) {
                        val candidate = candidates[index]
                        val distance = position - candidate
                        if (distance > WINDOW_SIZE) break
                        var length = 0
                        while (length < maxLength && input[candidate + length] == input[position + length]) length++
                        if (length > bestLength) {
                            bestLength = length
                            bestDistance = distance
                            if (length == MAX_MATCH) break
                        }
                    }
                }
            }
            if (bestLength >= 3) {
                writeLength(writer, bestLength)
                writeDistance(writer, bestDistance)
                for (offset in 0 until bestLength) addHistory(history, input, position + offset)
                position += bestLength
            } else {
                writeSymbol(writer, input[position].toInt() and 0xFF)
                addHistory(history, input, position)
                position++
            }
        }
        writeSymbol(writer, 256) // end of block
        return writer.finish()
    }

    fun decompress(input: ByteArray): ByteArray {
        val reader = BitReader(input)
        val output = ByteSink(256)
        var finalBlock = false
        while (!finalBlock) {
            finalBlock = reader.readBit() == 1
            require(reader.readBits(2) == 1) { "unsupported deflate block type" }
            while (true) {
                val symbol = readSymbol(reader)
                when {
                    symbol < 256 -> {
                        output.add(symbol.toByte())
                        require(output.size <= MAX_DECOMPRESSED_BYTES) { "invite payload too large" }
                    }

                    symbol == 256 -> break

                    symbol <= 285 -> {
                        val lengthIndex = symbol - 257
                        val length = LENGTH_BASE[lengthIndex] + reader.readBits(LENGTH_EXTRA[lengthIndex])
                        val distanceCode = reader.readBitsMsb(5)
                        require(distanceCode < 30) { "invalid distance code" }
                        val distance = DISTANCE_BASE[distanceCode] + reader.readBits(DISTANCE_EXTRA[distanceCode])
                        require(distance in 1..output.size) { "distance beyond output" }
                        require(output.size + length <= MAX_DECOMPRESSED_BYTES) { "invite payload too large" }
                        repeat(length) { output.add(output[output.size - distance]) }
                    }

                    else -> error("invalid fixed Huffman symbol")
                }
            }
        }
        return output.toByteArray()
    }

    private fun writeLength(writer: BitWriter, length: Int) {
        var code = 28
        while (code > 0 && length < LENGTH_BASE[code]) code--
        writeSymbol(writer, 257 + code)
        writer.writeBits(length - LENGTH_BASE[code], LENGTH_EXTRA[code])
    }

    private fun writeDistance(writer: BitWriter, distance: Int) {
        var code = 29
        while (code > 0 && distance < DISTANCE_BASE[code]) code--
        writer.writeHuffman(code, 5)
        writer.writeBits(distance - DISTANCE_BASE[code], DISTANCE_EXTRA[code])
    }

    private fun writeSymbol(writer: BitWriter, symbol: Int) {
        when {
            symbol <= 143 -> writer.writeHuffman(0x30 + symbol, 8)
            symbol <= 255 -> writer.writeHuffman(0x190 + symbol - 144, 9)
            symbol <= 279 -> writer.writeHuffman(symbol - 256, 7)
            else -> writer.writeHuffman(0xC0 + symbol - 280, 8)
        }
    }

    private fun readSymbol(reader: BitReader): Int {
        var code = 0
        for (length in 1..9) {
            code = (code shl 1) or reader.readBit()
            when {
                length == 7 && code <= 0x17 -> return 256 + code
                length == 8 && code in 0x30..0xBF -> return code - 0x30
                length == 8 && code in 0xC0..0xC7 -> return 280 + code - 0xC0
                length == 9 && code in 0x190..0x1FF -> return 144 + code - 0x190
            }
        }
        error("invalid fixed Huffman code")
    }

    private fun hash(input: ByteArray, position: Int): Int =
        ((input[position].toInt() and 0xFF) shl 16) or
            ((input[position + 1].toInt() and 0xFF) shl 8) or
            (input[position + 2].toInt() and 0xFF)

    private fun addHistory(history: HashMap<Int, MutableList<Int>>, input: ByteArray, position: Int) {
        if (position + 2 >= input.size) return
        val key = hash(input, position)
        val list = history.getOrPut(key) { ArrayList() }
        if (list.size >= HASH_CANDIDATES) list.removeAt(0)
        list.add(position)
    }

    private class BitWriter {
        private val sink = ByteSink(128)
        private var buffer = 0
        private var bits = 0

        fun writeBits(value: Int, count: Int) {
            buffer = buffer or (value shl bits)
            bits += count
            while (bits >= 8) {
                sink.add((buffer and 0xFF).toByte())
                buffer = buffer ushr 8
                bits -= 8
            }
        }

        fun writeHuffman(code: Int, length: Int) {
            for (bit in length - 1 downTo 0) writeBits((code ushr bit) and 1, 1)
        }

        fun finish(): ByteArray {
            if (bits > 0) {
                sink.add((buffer and 0xFF).toByte())
                buffer = 0
                bits = 0
            }
            return sink.toByteArray()
        }
    }

    private class BitReader(private val data: ByteArray) {
        private var bytePosition = 0
        private var bitPosition = 0

        fun readBit(): Int {
            require(bytePosition < data.size) { "truncated deflate stream" }
            val bit = (data[bytePosition].toInt() ushr bitPosition) and 1
            bitPosition++
            if (bitPosition == 8) {
                bitPosition = 0
                bytePosition++
            }
            return bit
        }

        fun readBits(count: Int): Int {
            var value = 0
            for (i in 0 until count) value = value or (readBit() shl i)
            return value
        }

        fun readBitsMsb(count: Int): Int {
            var value = 0
            repeat(count) { value = (value shl 1) or readBit() }
            return value
        }
    }
}

/** RFC 4648 base32 without padding, upper-case; keeps the QR text in alphanumeric mode. */
internal object InviteBase32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(ALPHABET[(buffer ushr bits) and 31])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    fun decode(text: String): ByteArray? {
        if (text.isEmpty()) return null
        val sink = ByteSink((text.length * 5 + 7) / 8)
        var buffer = 0
        var bits = 0
        for (raw in text) {
            val char = raw.uppercaseChar()
            val value = when (char) {
                in 'A'..'Z' -> char - 'A'
                in '2'..'7' -> char - '2' + 26
                else -> return null
            }
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                sink.add(((buffer ushr bits) and 0xFF).toByte())
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        // Leftover bits must be zero padding (RFC 4648 canonical form).
        if (bits > 0 && buffer != 0) return null
        return sink.toByteArray()
    }
}

private class ByteSink(initialCapacity: Int) {
    private var data = ByteArray(initialCapacity)
    var size = 0
        private set

    fun add(byte: Byte) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = byte
    }

    operator fun get(index: Int): Byte = data[index]

    fun toByteArray(): ByteArray = data.copyOf(size)
}
