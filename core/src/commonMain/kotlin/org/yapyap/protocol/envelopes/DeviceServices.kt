package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter

/**
 * A service a device offers the network, published with [GlobalEventPayload.SetDeviceServices]
 * (docs/headless/plan.md §9). A closed vocabulary on the wire: each service is a kind byte and a
 * length-prefixed body, so a kind this version does not know is kept as [Unknown] and encodes back
 * unchanged.
 */
internal sealed interface DeviceService {
    val kindWire: Byte

    fun encodeBody(): ByteArray

    /**
     * A STUN or TURN server for WebRTC's ICE. Readable by every member, as TURN credentials are meant
     * to be: every device of the network may relay its media through it.
     */
    data class IceServer(
        val urls: List<String>,
        val username: String?,
        val credential: String?,
        /** Fields from a newer writer that this version does not know, kept so the service encodes back unchanged. */
        val unknownExtensions: List<WireExtension> = emptyList(),
    ) : DeviceService {
        override val kindWire: Byte = KIND

        init {
            require(urls.size in 1..MAX_URLS) { "an ICE server needs 1 to $MAX_URLS urls" }
            urls.forEach { url ->
                require(URL_SCHEMES.any { url.startsWith(it) }) { "ICE url must be stun:, turn: or turns:" }
                require(url.encodeToByteArray().size <= MAX_URL_BYTES) { "ICE url exceeds $MAX_URL_BYTES bytes" }
            }
            require((username?.encodeToByteArray()?.size ?: 0) <= MAX_CREDENTIAL_BYTES) { "username too long" }
            require((credential?.encodeToByteArray()?.size ?: 0) <= MAX_CREDENTIAL_BYTES) { "credential too long" }
        }

        /**
         * Whether WebRTC can use it: every url is well-formed, and a TURN server has its credentials. One server
         * WebRTC refuses makes it refuse the whole connection, so a reader leaves out a service that is not usable.
         * Not a decode rule: the service is stored and passed on as its device published it.
         */
        val usable: Boolean
            get() = urls.all(::isValidUrl) &&
                    (urls.none(::isTurn) || (!username.isNullOrEmpty() && !credential.isNullOrEmpty()))

        override fun encodeBody(): ByteArray {
            val writer = ByteWriter(64)
            writer.writeByte(urls.size)
            urls.forEach { writer.writeString(it) }
            writer.writeNullableString(username)
            writer.writeNullableString(credential)
            WireExtensions.writeTrailing(writer, emptyList(), unknownExtensions)
            return writer.toByteArray()
        }

        companion object {
            const val KIND: Byte = 1
            const val MAX_URLS: Int = 8
            const val MAX_URL_BYTES: Int = 256
            const val MAX_CREDENTIAL_BYTES: Int = 256
            val URL_SCHEMES: List<String> = listOf("stun:", "turn:", "turns:")

            /** `scheme:host[:port][?transport=udp|tcp]` (RFC 7064, RFC 7065); a host is a name, an IPv4 or a `[IPv6]`. */
            private val URL =
                Regex("""(?:stun|turns?):(?:[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?|\[[0-9A-Fa-f:.]+\])(?::(\d{1,5}))?(\?transport=(?:udp|tcp))?""")

            /** Whether [url] is a STUN or TURN url WebRTC accepts. */
            fun isValidUrl(url: String): Boolean {
                val match = URL.matchEntire(url) ?: return false
                val port = match.groupValues[1]
                val transport = match.groupValues[2]
                return (port.isEmpty() || port.toInt() in 1..65535) && (transport.isEmpty() || isTurn(url))
            }

            /** Whether [url] names a TURN server, which needs a username and a credential. */
            fun isTurn(url: String): Boolean = url.startsWith("turn:") || url.startsWith("turns:")

            fun decodeBody(body: ByteArray): IceServer {
                val reader = ByteReader(body)
                val count = reader.readUnsignedByte()
                val urls = List(count) { reader.readBoundedString(MAX_URL_BYTES) }
                val username = reader.readBoundedNullableString(MAX_CREDENTIAL_BYTES)
                val credential = reader.readBoundedNullableString(MAX_CREDENTIAL_BYTES)
                val unknownExtensions = WireExtensions.readTrailing(reader)
                reader.requireFullyRead()
                return IceServer(urls, username, credential, unknownExtensions)
            }
        }
    }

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
        override val kindWire: Byte = KIND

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
            const val KIND: Byte = 2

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

    /** A service of a kind this version does not know: stored and re-encoded verbatim, ignored by readers. */
    class Unknown(override val kindWire: Byte, body: ByteArray) : DeviceService {
        private val body: ByteArray = body.copyOf()

        init {
            require(kindWire != IceServer.KIND && kindWire != PushGateway.KIND) {
                "kind $kindWire is a known device service kind"
            }
        }

        override fun encodeBody(): ByteArray = body.copyOf()

        override fun equals(other: Any?): Boolean =
            other is Unknown && kindWire == other.kindWire && body.contentEquals(other.body)

        override fun hashCode(): Int = 31 * kindWire + body.contentHashCode()

        override fun toString(): String = "Unknown(kindWire=$kindWire, ${body.size} bytes)"
    }

    companion object {
        const val MAX_SERVICES: Int = 16
        const val MAX_BODY_BYTES: Int = 4096

        /** The push-gateway entry of [services], or null when the device offers none. */
        fun pushGatewayIn(services: List<DeviceService>): PushGateway? =
            services.filterIsInstance<PushGateway>().firstOrNull()

        /** One service from its [kindWire] and [body], as stored or carried. */
        fun decode(kindWire: Byte, body: ByteArray): DeviceService = when (kindWire) {
            IceServer.KIND -> IceServer.decodeBody(body)
            PushGateway.KIND -> PushGateway.decodeBody(body)
            else -> Unknown(kindWire, body)
        }

        /** A device's whole list: a u8 count, then each service's kind byte and length-prefixed body. */
        fun writeList(writer: ByteWriter, services: List<DeviceService>) {
            require(services.size <= MAX_SERVICES) { "at most $MAX_SERVICES device services" }
            writer.writeByte(services.size)
            services.forEach {
                writer.writeByte(it.kindWire)
                writer.writeByteArray(it.encodeBody(), MAX_BODY_BYTES)
            }
        }

        fun readList(reader: ByteReader): List<DeviceService> {
            val count = reader.readUnsignedByte()
            require(count <= MAX_SERVICES) { "at most $MAX_SERVICES device services" }
            return List(count) { decode(reader.readByte(), reader.readByteArray(MAX_BODY_BYTES)) }
        }
    }
}
