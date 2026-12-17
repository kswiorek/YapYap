package org.yapyap.protocol.identity

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import kotlin.jvm.JvmInline

/**
 * Public key material with a type that says what it is. Equality compares content (a data class
 * over a bare [ByteArray] would compare identity). [bytes] is not copied: treat it as read-only.
 * Private keys live in crypto and are deliberately not part of this hierarchy, so a private key
 * can never stand where a wire key is expected.
 *
 * The key and id types are `public` only because SQLDelight-generated row classes name them;
 * constructors and contents stay internal.
 */
public sealed class PublicKey(internal val bytes: ByteArray) {
    final override fun equals(other: Any?): Boolean =
        this === other || (other != null && other::class == this::class && bytes.contentEquals((other as PublicKey).bytes))

    final override fun hashCode(): Int = 31 * this::class.hashCode() + bytes.contentHashCode()
}

/** Ed25519 public key. */
public class SigningPublicKey internal constructor(bytes: ByteArray) : PublicKey(bytes) {
    override fun toString(): String = "SigningPublicKey(${bytes.hexPrefix()})"

    /** Writes the key behind its wire tag (signing = 0); a reader expecting another type rejects it. */
    internal fun encode(writer: ByteWriter) {
        writer.writeByte(WIRE_TAG)
        writer.writeByteArray(bytes)
    }

    internal companion object {
        private const val WIRE_TAG = 0

        fun decode(reader: ByteReader): SigningPublicKey {
            val tag = reader.readUnsignedByte()
            require(tag == WIRE_TAG) { "Unexpected identity key tag: $tag (expected $WIRE_TAG)" }
            return SigningPublicKey(reader.readByteArray())
        }
    }
}

/** X25519 public key. */
public class EncryptionPublicKey internal constructor(bytes: ByteArray) : PublicKey(bytes) {
    override fun toString(): String = "EncryptionPublicKey(${bytes.hexPrefix()})"

    /** Writes the key behind its wire tag (encryption = 1); a reader expecting another type rejects it. */
    internal fun encode(writer: ByteWriter) {
        writer.writeByte(WIRE_TAG)
        writer.writeByteArray(bytes)
    }

    internal companion object {
        private const val WIRE_TAG = 1

        fun decode(reader: ByteReader): EncryptionPublicKey {
            val tag = reader.readUnsignedByte()
            require(tag == WIRE_TAG) { "Unexpected identity key tag: $tag (expected $WIRE_TAG)" }
            return EncryptionPublicKey(reader.readByteArray())
        }
    }
}

/** Signed-prekey id (`yapyap:spk-<hex>`, wire-visible in X3DH). */
@JvmInline
public value class SignedPreKeyId internal constructor(internal val value: String) {
    init {
        require(value.isNotBlank()) { "SignedPreKeyId must not be blank" }
    }

    override fun toString(): String = value
}

/** One-time-prekey id (`yapyap:opk-<hex>`, wire-visible in 4-DH upgrade offers). */
@JvmInline
public value class OneTimePreKeyId internal constructor(internal val value: String) {
    init {
        require(value.isNotBlank()) { "OneTimePreKeyId must not be blank" }
    }

    override fun toString(): String = value
}

private fun ByteArray.hexPrefix(): String =
    take(4).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') } + "…"
