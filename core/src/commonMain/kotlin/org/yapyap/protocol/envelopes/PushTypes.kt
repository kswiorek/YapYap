package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter

// Push vocabulary (docs/modules/mobile/push-notifications.md). The bounds are decode bounds, part of the format.

/** Decode bound for each [FcmClientConfig] field, in UTF-8 bytes. */
internal const val MAX_PUSH_CONFIG_FIELD_BYTES: Int = 256

/** Decode bound for an FCM registration token, in UTF-8 bytes. */
internal const val MAX_PUSH_TOKEN_BYTES: Int = 4096

/** Decode bound for a WebPush endpoint URL, in UTF-8 bytes. */
internal const val MAX_PUSH_ENDPOINT_BYTES: Int = 2048

/** Decode bound for the body of one push target, of any kind: it fits either known kind at its bounds. */
internal const val MAX_PUSH_TARGET_BYTES: Int = 8192

/** Decode bound for [SystemPayload.PushWake.sealedPayload]. */
internal const val MAX_PUSH_SEALED_PAYLOAD_BYTES: Int = 4096

/** An uncompressed P-256 point (a WebPush `p256dh` key): `0x04` and two 32-byte coordinates. */
internal const val P256_UNCOMPRESSED_POINT_BYTES: Int = 65

/** The WebPush `auth` secret (RFC 8291). */
internal const val WEB_PUSH_AUTH_SECRET_BYTES: Int = 16

/**
 * The public identifiers of a push gateway's Firebase project, which a phone needs to register for FCM under
 * that project. Google treats them as public client configuration: the gateway's service-account key, the
 * secret, never leaves the gateway.
 */
public data class FcmClientConfig(
    val projectId: String,
    val applicationId: String,
    val apiKey: String,
    val gcmSenderId: String,
) {
    init {
        requirePushText("projectId", projectId, MAX_PUSH_CONFIG_FIELD_BYTES)
        requirePushText("applicationId", applicationId, MAX_PUSH_CONFIG_FIELD_BYTES)
        requirePushText("apiKey", apiKey, MAX_PUSH_CONFIG_FIELD_BYTES)
        requirePushText("gcmSenderId", gcmSenderId, MAX_PUSH_CONFIG_FIELD_BYTES)
    }

    internal fun encode(writer: ByteWriter) {
        writer.writeString(projectId)
        writer.writeString(applicationId)
        writer.writeString(apiKey)
        writer.writeString(gcmSenderId)
    }

    internal companion object {
        fun decode(reader: ByteReader): FcmClientConfig {
            val projectId = reader.readBoundedString(MAX_PUSH_CONFIG_FIELD_BYTES)
            val applicationId = reader.readBoundedString(MAX_PUSH_CONFIG_FIELD_BYTES)
            val apiKey = reader.readBoundedString(MAX_PUSH_CONFIG_FIELD_BYTES)
            val gcmSenderId = reader.readBoundedString(MAX_PUSH_CONFIG_FIELD_BYTES)
            return FcmClientConfig(projectId, applicationId, apiKey, gcmSenderId)
        }
    }
}

internal enum class PushTargetKind(val wireValue: Byte) {
    FCM(1),
    UNIFIED_PUSH(2),
    ALERT(3);

    companion object {
        /** The kind written as [value], or null for a kind this version does not know. */
        fun fromWireValue(value: Byte): PushTargetKind? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Where a device is woken, carried by [GlobalEventPayload.SetPushTarget]. It names no provider: any that can reach
 * the target may push to it, and looks it up on the chain itself.
 *
 * Wire form: the kind byte, then the body as a length-prefixed byte array, so a decoder keeps the body of a kind
 * it does not know ([Unknown]) and writes it back unchanged.
 *
 * A target's token or endpoint lets its holder push to the device, so [toString] leaves them out.
 */
internal sealed interface PushTarget {
    val kindWire: Byte

    /**
     * Whether an accepted push makes the device start and connect. Where it doesn't, the device is heard from only once
     * its user opens the app, so an accepted push is all that a sender can do.
     */
    val wakesDevice: Boolean

    /** The body: what follows the kind byte and the length. */
    fun encodeBody(): ByteArray

    /**
     * Woken through FCM with [token], which Google issued under the Firebase project [projectId]. Every device that
     * offers that project ([DeviceService.PushGateway]) can push to it.
     */
    data class Fcm(val projectId: String, val token: String) : PushTarget {
        override val kindWire: Byte = PushTargetKind.FCM.wireValue
        override val wakesDevice: Boolean get() = true

        init {
            requirePushText("projectId", projectId, MAX_PUSH_CONFIG_FIELD_BYTES)
            requirePushText("token", token, MAX_PUSH_TOKEN_BYTES)
        }

        override fun encodeBody(): ByteArray {
            val writer = ByteWriter(8 + projectId.length + token.length)
            writer.writeString(projectId)
            writer.writeString(token)
            return writer.toByteArray()
        }

        override fun toString(): String = "Fcm(projectId=$projectId, token of ${token.length} chars)"

        companion object {
            fun decodeBody(body: ByteArray): Fcm {
                val reader = ByteReader(body)
                val projectId = reader.readBoundedString(MAX_PUSH_CONFIG_FIELD_BYTES)
                val token = reader.readBoundedString(MAX_PUSH_TOKEN_BYTES)
                reader.requireFullyRead()
                return Fcm(projectId, token)
            }
        }
    }

    /**
     * Woken through a UnifiedPush distributor's WebPush endpoint (RFC 8030), with the payload encrypted to
     * [p256dhPublicKey] and [authSecret] (RFC 8291). Posted to by any device that forwards UnifiedPush, never by a
     * sender that doesn't, whose address the push server would learn.
     */
    class UnifiedPush(
        val endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
    ) : PushTarget {
        override val kindWire: Byte = PushTargetKind.UNIFIED_PUSH.wireValue
        override val wakesDevice: Boolean get() = true

        val p256dhPublicKey: ByteArray = p256dhPublicKey.copyOf()
        val authSecret: ByteArray = authSecret.copyOf()

        init {
            requirePushEndpoint(endpointUrl)
            requireP256Point("p256dhPublicKey", this.p256dhPublicKey)
            require(this.authSecret.size == WEB_PUSH_AUTH_SECRET_BYTES) {
                "authSecret must be $WEB_PUSH_AUTH_SECRET_BYTES bytes"
            }
        }

        override fun encodeBody(): ByteArray {
            val writer = ByteWriter(
                16 + endpointUrl.length + P256_UNCOMPRESSED_POINT_BYTES + WEB_PUSH_AUTH_SECRET_BYTES,
            )
            writer.writeString(endpointUrl)
            writer.writeByteArray(p256dhPublicKey)
            writer.writeByteArray(authSecret)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean =
            other is UnifiedPush &&
                    endpointUrl == other.endpointUrl &&
                    p256dhPublicKey.contentEquals(other.p256dhPublicKey) &&
                    authSecret.contentEquals(other.authSecret)

        override fun hashCode(): Int {
            var result = endpointUrl.hashCode()
            result = 31 * result + p256dhPublicKey.contentHashCode()
            result = 31 * result + authSecret.contentHashCode()
            return result
        }

        override fun toString(): String = "UnifiedPush"

        companion object {
            fun decodeBody(body: ByteArray): UnifiedPush {
                val reader = ByteReader(body)
                val endpointUrl = reader.readBoundedString(MAX_PUSH_ENDPOINT_BYTES)
                val p256dhPublicKey = reader.readByteArray(P256_UNCOMPRESSED_POINT_BYTES)
                val authSecret = reader.readByteArray(WEB_PUSH_AUTH_SECRET_BYTES)
                reader.requireFullyRead()
                return UnifiedPush(endpointUrl, p256dhPublicKey, authSecret)
            }
        }
    }

    /**
     * Not woken: [endpointUrl] shows the device's user a notification for any request posted to it, and the user opens
     * the app. For a system that lets no push of ours start the app. The URL holds all the notification says, so nothing
     * is sent with it. Posted to by the devices that forward UnifiedPush.
     */
    data class Alert(val endpointUrl: String) : PushTarget {
        override val kindWire: Byte = PushTargetKind.ALERT.wireValue
        override val wakesDevice: Boolean get() = false

        init {
            requirePushEndpoint(endpointUrl)
        }

        override fun encodeBody(): ByteArray {
            val writer = ByteWriter(4 + endpointUrl.length)
            writer.writeString(endpointUrl)
            return writer.toByteArray()
        }

        override fun toString(): String = "Alert"

        companion object {
            fun decodeBody(body: ByteArray): Alert {
                val reader = ByteReader(body)
                val endpointUrl = reader.readBoundedString(MAX_PUSH_ENDPOINT_BYTES)
                reader.requireFullyRead()
                return Alert(endpointUrl)
            }
        }
    }

    /**
     * A target of a kind this version does not know, produced only by decode: this device can neither use nor
     * build one. Its body is kept so the event encodes back unchanged.
     */
    class Unknown(override val kindWire: Byte, body: ByteArray) : PushTarget {
        /** This device can't push to it at all. */
        override val wakesDevice: Boolean get() = false
        private val body: ByteArray = body.copyOf()

        init {
            require(PushTargetKind.fromWireValue(kindWire) == null) { "kind $kindWire is a known push target kind" }
            require(this.body.size <= MAX_PUSH_TARGET_BYTES) { "push target body exceeds $MAX_PUSH_TARGET_BYTES bytes" }
        }

        override fun encodeBody(): ByteArray = body.copyOf()

        override fun equals(other: Any?): Boolean =
            other is Unknown && kindWire == other.kindWire && body.contentEquals(other.body)

        override fun hashCode(): Int = 31 * kindWire + body.contentHashCode()

        override fun toString(): String = "Unknown(kindWire=$kindWire, ${body.size} bytes)"
    }

    companion object {
        fun write(writer: ByteWriter, target: PushTarget) {
            writer.writeByte(target.kindWire)
            writer.writeByteArray(target.encodeBody(), MAX_PUSH_TARGET_BYTES)
        }

        fun read(reader: ByteReader): PushTarget {
            val kindWire = reader.readByte()
            return decode(kindWire, reader.readByteArray(MAX_PUSH_TARGET_BYTES))
        }

        /** The target of kind [kindWire] with [body]: [Unknown] for a kind this version does not know. */
        fun decode(kindWire: Byte, body: ByteArray): PushTarget =
            when (PushTargetKind.fromWireValue(kindWire)) {
                PushTargetKind.FCM -> Fcm.decodeBody(body)
                PushTargetKind.UNIFIED_PUSH -> UnifiedPush.decodeBody(body)
                PushTargetKind.ALERT -> Alert.decodeBody(body)
                null -> Unknown(kindWire, body)
            }
    }
}

/** Fails unless [value] is not blank and at most [maxBytes] in UTF-8. */
internal fun requirePushText(name: String, value: String, maxBytes: Int) {
    require(value.isNotBlank()) { "$name must not be blank" }
    require(value.encodeToByteArray().size <= maxBytes) { "$name exceeds $maxBytes bytes" }
}

/** Fails unless [endpointUrl] is an https URL of at most [MAX_PUSH_ENDPOINT_BYTES]. */
private fun requirePushEndpoint(endpointUrl: String) {
    requirePushText("endpointUrl", endpointUrl, MAX_PUSH_ENDPOINT_BYTES)
    require(endpointUrl.startsWith("https://")) { "endpointUrl must be an https URL" }
}

/** Fails unless [key] is an uncompressed P-256 point: [P256_UNCOMPRESSED_POINT_BYTES] bytes starting with `0x04`. */
internal fun requireP256Point(name: String, key: ByteArray) {
    require(key.size == P256_UNCOMPRESSED_POINT_BYTES && key[0] == UNCOMPRESSED_POINT_PREFIX) {
        "$name must be an uncompressed P-256 point"
    }
}

private const val UNCOMPRESSED_POINT_PREFIX: Byte = 0x04
