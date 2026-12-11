package org.yapyap.protocol.envelopes

/**
 * An explicit add or remove of a reaction or a pin, never a toggle. Public because the `message_reactions.op`
 * column stores it (SQLDelight's generated classes are public).
 */
public enum class MarkOp(internal val wireValue: Byte) {
    ADD(1),
    REMOVE(2);

    internal companion object {
        fun fromWireValue(value: Byte): MarkOp {
            val op = entries.firstOrNull { it.wireValue == value }
            require(op != null) { "Unsupported mark op value: $value" }
            return op
        }
    }
}

/** Framing bound on a reaction key's UTF-8 bytes (a protocol constant, like the thread-name bounds). */
internal const val MAX_REACTION_KEY_BYTES: Int = 64

internal fun requireValidReactionKey(key: String) {
    require(key.isNotBlank()) { "reaction key must not be blank" }
    require(key.encodeToByteArray().size <= MAX_REACTION_KEY_BYTES) {
        "reaction key exceeds $MAX_REACTION_KEY_BYTES bytes"
    }
}
