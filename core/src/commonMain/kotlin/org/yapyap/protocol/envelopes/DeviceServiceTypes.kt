package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter

/** Decode bound for the entries of one [GlobalEventPayload.SetDeviceServices]: one per kind at most. */
internal const val MAX_DEVICE_SERVICES: Int = 32

/** Decode bound for the body of one [DeviceService] entry, of any kind. */
internal const val MAX_DEVICE_SERVICE_BYTES: Int = 4096

/** Smallest encoded entry: its kind byte and an empty body's length. */
private const val MIN_DEVICE_SERVICE_ENTRY_BYTES = 1 + 4

/**
 * Kind 2 is reserved for STUN/TURN servers (`IceServer`), which come with the WebRTC work that reads them;
 * until then a kind-2 entry decodes as [DeviceService.Unknown].
 */
internal enum class DeviceServiceKind(val wireValue: Byte) {
    PUSH_GATEWAY(1);

    companion object {
        /** The kind written as [value], or null for a kind this version does not know. */
        fun fromWireValue(value: Byte): DeviceServiceKind? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * One service a device offers the network: an entry of [GlobalEventPayload.SetDeviceServices]. Every member
 * reads every entry, so an entry never holds a secret.
 *
 * Wire form: the kind byte, then the body as a length-prefixed byte array, so a decoder keeps the body of a kind
 * it does not know ([Unknown]) and writes it back unchanged.
 */
internal sealed interface DeviceService {
    val kindWire: Byte

    /** The body: what follows the kind byte and the length. */
    fun encodeBody(): ByteArray

    /**
     * A push gateway: it forwards `PushWake`s to FCM under the Firebase project [fcm] names, and posts WebPush
     * with the VAPID key [vapidPublicKey] (a 65-byte uncompressed P-256 point). It offers at least one of the
     * two; a gateway is withdrawn by leaving its entry out of the device's list.
     */
    class PushGateway(
        val fcm: FcmClientConfig?,
        vapidPublicKey: ByteArray?,
        /** Fields from a newer writer that this version does not know, kept so the entry encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : DeviceService {
        override val kindWire: Byte = DeviceServiceKind.PUSH_GATEWAY.wireValue

        val vapidPublicKey: ByteArray? = vapidPublicKey?.copyOf()

        init {
            require(fcm != null || this.vapidPublicKey != null) { "a push gateway offers FCM, VAPID or both" }
            this.vapidPublicKey?.let { requireP256Point("vapidPublicKey", it) }
        }

        override fun encodeBody(): ByteArray {
            val writer = ByteWriter(16 + P256_UNCOMPRESSED_POINT_BYTES)
            writer.writeNullable(fcm) { it.encode(writer) }
            writer.writeNullableByteArray(vapidPublicKey)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean =
            other is PushGateway &&
                    fcm == other.fcm &&
                    vapidPublicKey.contentEquals(other.vapidPublicKey) &&
                    unknownExtensions == other.unknownExtensions

        override fun hashCode(): Int {
            var result = fcm?.hashCode() ?: 0
            result = 31 * result + (vapidPublicKey?.contentHashCode() ?: 0)
            result = 31 * result + unknownExtensions.hashCode()
            return result
        }

        override fun toString(): String =
            "PushGateway(fcm=$fcm, vapid=${vapidPublicKey != null}, ${unknownExtensions.size} unknown extensions)"

        companion object {
            fun decodeBody(body: ByteArray): PushGateway {
                val reader = ByteReader(body)
                val fcm = reader.readNullable { FcmClientConfig.decode(reader) }
                val vapidPublicKey = reader.readNullableByteArray(P256_UNCOMPRESSED_POINT_BYTES)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return PushGateway(fcm, vapidPublicKey, unknownExtensions)
            }
        }
    }

    /**
     * An entry of a kind this version does not know, produced only by decode: this device neither uses nor
     * builds one. Its body is kept so the event encodes back unchanged.
     */
    class Unknown(override val kindWire: Byte, body: ByteArray) : DeviceService {
        private val body: ByteArray = body.copyOf()

        init {
            require(DeviceServiceKind.fromWireValue(kindWire) == null) {
                "kind $kindWire is a known device service kind"
            }
            require(this.body.size <= MAX_DEVICE_SERVICE_BYTES) {
                "device service body exceeds $MAX_DEVICE_SERVICE_BYTES bytes"
            }
        }

        override fun encodeBody(): ByteArray = body.copyOf()

        override fun equals(other: Any?): Boolean =
            other is Unknown && kindWire == other.kindWire && body.contentEquals(other.body)

        override fun hashCode(): Int = 31 * kindWire + body.contentHashCode()

        override fun toString(): String = "Unknown(kindWire=$kindWire, ${body.size} bytes)"
    }

    companion object {
        /** The push-gateway entry of [services], or null when the device offers none. */
        internal fun pushGatewayIn(services: List<DeviceService>): PushGateway? =
            services.filterIsInstance<PushGateway>().firstOrNull()

        /** Writes [services] as an `Int` count followed by the entries, in list order. */
        fun writeList(writer: ByteWriter, services: List<DeviceService>) {
            require(services.size <= MAX_DEVICE_SERVICES) { "more than $MAX_DEVICE_SERVICES device services" }
            writer.writeInt(services.size)
            services.forEach {
                writer.writeByte(it.kindWire)
                writer.writeByteArray(it.encodeBody(), MAX_DEVICE_SERVICE_BYTES)
            }
        }

        /**
         * Reads a list written by [writeList]. The count is checked against [MAX_DEVICE_SERVICES] and the bytes
         * left, and each body against [MAX_DEVICE_SERVICE_BYTES], before anything is allocated.
         */
        fun readList(reader: ByteReader): List<DeviceService> {
            val count = reader.readCount(MAX_DEVICE_SERVICES, MIN_DEVICE_SERVICE_ENTRY_BYTES)
            return List(count) {
                val kindWire = reader.readByte()
                decode(kindWire, reader.readByteArray(MAX_DEVICE_SERVICE_BYTES))
            }
        }

        /** The entry of kind [kindWire] with [body]: [Unknown] for a kind this version does not know. */
        fun decode(kindWire: Byte, body: ByteArray): DeviceService =
            when (DeviceServiceKind.fromWireValue(kindWire)) {
                DeviceServiceKind.PUSH_GATEWAY -> PushGateway.decodeBody(body)
                null -> Unknown(kindWire, body)
            }
    }
}
