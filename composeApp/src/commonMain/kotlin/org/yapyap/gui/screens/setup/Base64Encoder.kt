package org.yapyap.gui.screens.setup

import kotlin.io.encoding.Base64

/**
 * Invite bytes travel as opaque base64 text: the GUI never inspects the payload, it only encodes
 * (display) and decodes (sponsor paste).
 */
object Base64Encoder {
    fun encode(bytes: ByteArray): String = Base64.encode(bytes)

    /** Whitespace-tolerant (pasted codes may be line-wrapped); null on any malformed or empty input. */
    fun decode(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) return null
        return try {
            Base64.decode(clean)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
