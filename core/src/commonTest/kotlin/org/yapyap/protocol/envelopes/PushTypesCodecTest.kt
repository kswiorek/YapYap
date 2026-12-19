package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.PeerId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The push wire vocabulary: device services ([GlobalEventPayload.SetDeviceServices]) and push targets
 * ([GlobalEventPayload.SetPushTarget]).
 */
class PushTypesCodecTest {

    private val gatewayDevice = PeerId("gateway-device")
    private val fcmConfig = FcmClientConfig(
        projectId = "yapyap-push",
        applicationId = "1:123456789012:android:0123456789abcdef",
        apiKey = "AIzaSyExampleExampleExampleExample0",
        gcmSenderId = "123456789012",
    )
    private val p256Point = ByteArray(P256_UNCOMPRESSED_POINT_BYTES) { if (it == 0) 0x04 else it.toByte() }
    private val authSecret = ByteArray(WEB_PUSH_AUTH_SECRET_BYTES) { (it + 1).toByte() }
    private val unknownTags = listOf(WireExtension(0x4000, byteArrayOf(7, 9)))

    private fun unifiedPush(gateway: PeerId? = gatewayDevice) =
        PushTarget.UnifiedPush("https://ntfy.sh/upAbCdEf?up=1", p256Point, authSecret, gateway)

    /** A SET_DEVICE_SERVICES body written by hand: the kind byte, the count, then each (kind, body) entry. */
    private fun rawDeviceServices(vararg entries: Pair<Byte, ByteArray>, count: Int = entries.size): ByteArray {
        val writer = ByteWriter(64)
        writer.writeByte(GlobalEventKind.SET_DEVICE_SERVICES.wireValue)
        writer.writeInt(count)
        entries.forEach { (kind, body) ->
            writer.writeByte(kind)
            writer.writeByteArray(body)
        }
        return writer.toByteArray()
    }

    /** A SET_PUSH_TARGET body written by hand, carrying one target of [kind] with [body]. */
    private fun rawPushTarget(kind: Byte, body: ByteArray): ByteArray {
        val writer = ByteWriter(64)
        writer.writeByte(GlobalEventKind.SET_PUSH_TARGET.wireValue)
        writer.writeByte(1)
        writer.writeByte(kind)
        writer.writeByteArray(body)
        return writer.toByteArray()
    }

    private val gatewayKind: Byte = DeviceServiceKind.PUSH_GATEWAY.wireValue
    private val iceServerKind: Byte = 2

    // --- SetDeviceServices

    @Test
    fun setDeviceServices_pushGatewayShapes_roundTrip() {
        for (gateway in listOf(
            DeviceService.PushGateway(fcmConfig, p256Point),
            DeviceService.PushGateway(fcmConfig, null),
            DeviceService.PushGateway(null, p256Point),
        )) {
            val original = GlobalEventPayload.SetDeviceServices(listOf(gateway))

            val decoded = GlobalEventPayload.decode(original.encode())

            assertEquals(original, decoded, gateway.toString())
            assertContentEquals(original.encode(), decoded.encode(), gateway.toString())
        }
    }

    @Test
    fun setDeviceServices_emptyList_roundTrips() {
        val original = GlobalEventPayload.SetDeviceServices(emptyList())

        val decoded = GlobalEventPayload.decode(original.encode())

        assertIs<GlobalEventPayload.SetDeviceServices>(decoded)
        assertEquals(emptyList(), decoded.services)
        assertEquals(GlobalEventKind.SET_DEVICE_SERVICES, decoded.kind)
    }

    @Test
    fun setDeviceServices_unknownEntryBesideGateway_roundTripsByteForByte() {
        val gateway = DeviceService.PushGateway(fcmConfig, p256Point)
        val bytes = rawDeviceServices(gatewayKind to gateway.encodeBody(), iceServerKind to byteArrayOf(9, 8, 7))

        val decoded = GlobalEventPayload.decode(bytes)

        assertIs<GlobalEventPayload.SetDeviceServices>(decoded)
        assertEquals(gateway, decoded.services[0])
        val unknown = assertIs<DeviceService.Unknown>(decoded.services[1])
        assertEquals(iceServerKind, unknown.kindWire)
        assertContentEquals(byteArrayOf(9, 8, 7), unknown.encodeBody())
        assertContentEquals(bytes, decoded.encode())
    }

    @Test
    fun setDeviceServices_twoEntriesOfOneKind_refused() {
        val body = DeviceService.PushGateway(null, p256Point).encodeBody()
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawDeviceServices(gatewayKind to body, gatewayKind to body))
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(
                rawDeviceServices(iceServerKind to byteArrayOf(1), iceServerKind to byteArrayOf(2)),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.SetDeviceServices(
                listOf(DeviceService.PushGateway(null, p256Point), DeviceService.PushGateway(fcmConfig, null)),
            )
        }
    }

    @Test
    fun setDeviceServices_overBoundCountOrBody_refused() {
        val entries = Array(MAX_DEVICE_SERVICES + 1) { (it + 10).toByte() to byteArrayOf() }
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.decode(rawDeviceServices(*entries)) }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawDeviceServices(gatewayKind to byteArrayOf(), count = Int.MAX_VALUE))
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawDeviceServices(iceServerKind to ByteArray(MAX_DEVICE_SERVICE_BYTES + 1)))
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.SetDeviceServices(entries.map { (kind, body) -> DeviceService.Unknown(kind, body) })
        }
    }

    // --- PushGateway

    @Test
    fun pushGateway_neitherFcmNorVapid_refused() {
        assertFailsWith<IllegalArgumentException> { DeviceService.PushGateway(null, null) }
        val writer = ByteWriter(2)
        writer.writeByte(0)
        writer.writeByte(0)
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawDeviceServices(gatewayKind to writer.toByteArray()))
        }
    }

    @Test
    fun pushGateway_vapidKeyNotAnUncompressedPoint_refused() {
        assertFailsWith<IllegalArgumentException> { DeviceService.PushGateway(null, p256Point.copyOf(64)) }
        val compressedPrefix = p256Point.copyOf().also { it[0] = 0x02 }
        assertFailsWith<IllegalArgumentException> { DeviceService.PushGateway(null, compressedPrefix) }
    }

    @Test
    fun pushGateway_bodyWithUnknownExtensions_roundTripsByteForByte() {
        val extensionBlock = byteArrayOf(0, 1, 0x40, 0x00, 0, 2, 7, 9)
        val body = DeviceService.PushGateway(fcmConfig, p256Point).encodeBody() + extensionBlock

        val decoded = DeviceService.decode(gatewayKind, body)

        assertIs<DeviceService.PushGateway>(decoded)
        assertEquals(unknownTags, decoded.unknownExtensions)
        assertContentEquals(body, decoded.encodeBody())
    }

    @Test
    fun fcmClientConfig_blankOrOverBoundField_refused() {
        val tooLong = "x".repeat(MAX_PUSH_CONFIG_FIELD_BYTES + 1)
        assertFailsWith<IllegalArgumentException> { fcmConfig.copy(projectId = " ") }
        assertFailsWith<IllegalArgumentException> { fcmConfig.copy(applicationId = "") }
        assertFailsWith<IllegalArgumentException> { fcmConfig.copy(apiKey = tooLong) }
        assertFailsWith<IllegalArgumentException> { fcmConfig.copy(gcmSenderId = tooLong) }
        val writer = ByteWriter(MAX_PUSH_CONFIG_FIELD_BYTES * 2)
        writer.writeByte(1)
        writer.writeString(tooLong)
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawDeviceServices(gatewayKind to writer.toByteArray()))
        }
    }

    @Test
    fun deviceServiceUnknown_knownKind_refused() {
        assertFailsWith<IllegalArgumentException> { DeviceService.Unknown(gatewayKind, byteArrayOf(1)) }
    }

    // --- SetPushTarget

    @Test
    fun setPushTarget_everyTargetShape_roundTrips() {
        for (target in listOf(
            PushTarget.Fcm(gatewayDevice, "f".repeat(142)),
            unifiedPush(gateway = gatewayDevice),
            unifiedPush(gateway = null),
            null,
        )) {
            val original = GlobalEventPayload.SetPushTarget(target)

            val decoded = GlobalEventPayload.decode(original.encode())

            assertEquals(original, decoded, target.toString())
            assertContentEquals(original.encode(), decoded.encode(), target.toString())
        }
    }

    @Test
    fun setPushTarget_unknownKind_roundTripsByteForByte() {
        val bytes = rawPushTarget(kind = 3, body = byteArrayOf(5, 6, 7))

        val decoded = GlobalEventPayload.decode(bytes)

        assertIs<GlobalEventPayload.SetPushTarget>(decoded)
        val unknown = assertIs<PushTarget.Unknown>(decoded.target)
        assertEquals(3.toByte(), unknown.kindWire)
        assertContentEquals(byteArrayOf(5, 6, 7), unknown.encodeBody())
        assertContentEquals(bytes, decoded.encode())
    }

    @Test
    fun setPushTarget_clear_decodesWithoutTarget() {
        val decoded = GlobalEventPayload.decode(GlobalEventPayload.SetPushTarget(null).encode())

        assertIs<GlobalEventPayload.SetPushTarget>(decoded)
        assertNull(decoded.target)
        assertEquals(GlobalEventKind.SET_PUSH_TARGET, decoded.kind)
    }

    @Test
    fun setPushTarget_overBoundTargetBody_refused() {
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawPushTarget(kind = 3, body = ByteArray(MAX_PUSH_TARGET_BYTES + 1)))
        }
        assertFailsWith<IllegalArgumentException> { PushTarget.Unknown(3, ByteArray(MAX_PUSH_TARGET_BYTES + 1)) }
    }

    @Test
    fun fcmTarget_blankOrOverBoundToken_refused() {
        assertFailsWith<IllegalArgumentException> { PushTarget.Fcm(gatewayDevice, " ") }
        val tooLong = "t".repeat(MAX_PUSH_TOKEN_BYTES + 1)
        assertFailsWith<IllegalArgumentException> { PushTarget.Fcm(gatewayDevice, tooLong) }
        val writer = ByteWriter(MAX_PUSH_TOKEN_BYTES * 2)
        writer.writePeerId(gatewayDevice)
        writer.writeString(tooLong)
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawPushTarget(PushTargetKind.FCM.wireValue, writer.toByteArray()))
        }
    }

    @Test
    fun unifiedPushTarget_badEndpointOrKeys_refused() {
        assertFailsWith<IllegalArgumentException> {
            PushTarget.UnifiedPush("http://ntfy.sh/upAbCdEf", p256Point, authSecret)
        }
        assertFailsWith<IllegalArgumentException> {
            PushTarget.UnifiedPush("https://" + "e".repeat(MAX_PUSH_ENDPOINT_BYTES), p256Point, authSecret)
        }
        assertFailsWith<IllegalArgumentException> {
            PushTarget.UnifiedPush("https://ntfy.sh/up", p256Point.copyOf().also { it[0] = 0x03 }, authSecret)
        }
        assertFailsWith<IllegalArgumentException> {
            PushTarget.UnifiedPush("https://ntfy.sh/up", p256Point, authSecret.copyOf(15))
        }
        val body = unifiedPush().encodeBody()
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.decode(rawPushTarget(PushTargetKind.UNIFIED_PUSH.wireValue, body + byteArrayOf(0)))
        }
    }

    @Test
    fun pushTargetUnknown_knownKind_refused() {
        assertFailsWith<IllegalArgumentException> { PushTarget.Unknown(PushTargetKind.FCM.wireValue, byteArrayOf()) }
    }

    @Test
    fun pushTarget_toString_leavesOutTokenAndEndpoint() {
        val token = "secret-token-value"
        val fcm = PushTarget.Fcm(gatewayDevice, token).toString()
        val webPush = unifiedPush().toString()

        assertFalse(token in fcm, fcm)
        assertFalse("ntfy.sh" in webPush, webPush)
        assertTrue(gatewayDevice.id in fcm, fcm)
    }
}
