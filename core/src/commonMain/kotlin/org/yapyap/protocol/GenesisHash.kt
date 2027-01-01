package org.yapyap.protocol

/**
 * Names a network by its founding event: SHA-256 of the signed bytes of the genesis `AddAccount`. Unlike the event's
 * message id, which its author chose freely, no other event can have it.
 */
internal class GenesisHash(val bytes: ByteArray) {
    init {
        require(bytes.size == GENESIS_HASH_BYTES) { "GenesisHash must be $GENESIS_HASH_BYTES bytes but was ${bytes.size}" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is GenesisHash && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = bytes.toHexString()
}

internal const val GENESIS_HASH_BYTES: Int = 32
