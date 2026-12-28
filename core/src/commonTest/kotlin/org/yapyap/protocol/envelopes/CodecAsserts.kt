package org.yapyap.protocol.envelopes

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Every named case encodes, decodes to what [assertSame] accepts as the same value, and encodes to the same bytes
 * again. [assertSame] gets the case's name for its failure message.
 */
internal fun <T> assertRoundTrips(
    encode: (T) -> ByteArray,
    decode: (ByteArray) -> T,
    vararg cases: Pair<String, T>,
    assertSame: (expected: T, actual: T, case: String) -> Unit = { expected, actual, case ->
        assertEquals(expected, actual, case)
    },
) {
    for ((case, original) in cases) {
        val bytes = encode(original)
        val decoded = decode(bytes)
        assertSame(original, decoded, case)
        assertContentEquals(bytes, encode(decoded), case)
    }
}

/** Every named case is refused with an [IllegalArgumentException], whether it builds a value or decodes one. */
internal fun assertEveryRefused(vararg cases: Pair<String, () -> Any?>) {
    for ((case, attempt) in cases) {
        assertFailsWith<IllegalArgumentException>(case) { attempt() }
    }
}

/** [decode] refuses [bytes] cut off at every length short of the whole. */
internal fun assertEveryTruncationRefused(bytes: ByteArray, decode: (ByteArray) -> Any?) {
    for (length in bytes.indices) {
        assertFailsWith<IllegalArgumentException>("cut to $length of ${bytes.size} bytes") {
            decode(bytes.copyOf(length))
        }
    }
}
