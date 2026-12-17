package org.yapyap.protocol.identity

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.PeerId

/**
 * What a device presents about itself: its id, public identity keys and, when known, its
 * current signed prekey. Carried in bootstrap payloads and stored in `devices`.
 */
internal data class DeviceIdentity(
    val deviceId: PeerId,
    val signingKey: SigningPublicKey,
    val encryptionKey: EncryptionPublicKey,
    val signedPreKey: SignedPreKey? = null,
) {
    fun encode(writer: ByteWriter) {
        writer.writePeerId(deviceId)
        signingKey.encode(writer)
        encryptionKey.encode(writer)
        writer.writeNullable(signedPreKey) { it.encode(writer) }
    }

    companion object {
        fun decode(reader: ByteReader): DeviceIdentity {
            val deviceId = reader.readPeerId()
            val signingKey = SigningPublicKey.decode(reader)
            val encryptionKey = EncryptionPublicKey.decode(reader)
            val signedPreKey = reader.readNullable { SignedPreKey.decode(reader) }
            return DeviceIdentity(deviceId, signingKey, encryptionKey, signedPreKey)
        }
    }
}

/**
 * What an account presents about itself. [signingKey] is null for the key-less stand-in a
 * newly added device starts on, until the fold confirms its real account.
 */
internal data class AccountIdentity(
    val accountId: AccountId,
    val displayName: String,
    val signingKey: SigningPublicKey? = null,
) {
    fun encode(writer: ByteWriter) {
        writer.writeString(accountId.id)
        writer.writeString(displayName)
        writer.writeNullable(signingKey) { it.encode(writer) }
    }

    companion object {
        fun decode(reader: ByteReader): AccountIdentity {
            val accountId = AccountId(reader.readString())
            val displayName = reader.readString()
            val signingKey = reader.readNullable { SigningPublicKey.decode(reader) }
            return AccountIdentity(accountId, displayName, signingKey)
        }
    }
}

/** The public half of a device's signed prekey, as peers see it. */
internal class SignedPreKey(
    val id: SignedPreKeyId,
    val deviceId: PeerId,
    val publicKey: EncryptionPublicKey,
    /** The device's signing key over [publicKey]. */
    val signature: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is SignedPreKey && id == other.id && deviceId == other.deviceId &&
                publicKey == other.publicKey && signature.contentEquals(other.signature))

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + deviceId.hashCode()
        result = 31 * result + publicKey.hashCode()
        result = 31 * result + signature.contentHashCode()
        return result
    }

    override fun toString(): String = "SignedPreKey(id=$id, deviceId=$deviceId)"

    /**
     * Public-only serialization. The trailing active flag and creation time are kept for wire
     * compatibility: always written as active / unknown, ignored on read.
     */
    fun encode(writer: ByteWriter) {
        writer.writeByte(WIRE_VERSION)
        writer.writeString(id.value)
        writer.writeByteArray(publicKey.bytes)
        writer.writeByteArray(signature)
        writer.writePeerId(deviceId)
        writer.writeByte(1)
        writer.writeByte(0)
    }

    companion object {
        private const val WIRE_VERSION = 1

        fun decode(reader: ByteReader): SignedPreKey {
            val version = reader.readUnsignedByte()
            require(version == WIRE_VERSION) { "Unsupported signed prekey wire version: $version" }
            val id = SignedPreKeyId(reader.readString())
            val publicKey = EncryptionPublicKey(reader.readByteArray())
            val signature = reader.readByteArray()
            val deviceId = reader.readPeerId()
            reader.readByte()
            reader.readNullable { reader.readLong() }
            return SignedPreKey(id, deviceId, publicKey, signature)
        }
    }
}
