package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteWriter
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

    private val fcmConfig = FcmClientConfig(
        projectId = "yapyap-push",
        applicationId = "1:123456789012:android:0123456789abcdef",
        apiKey = "AIzaSyExampleExampleExampleExample0",
        gcmSenderId = "123456789012",
    )
    private val p256Point = ByteArray(P256_UNCOMPRESSED_POINT_BYTES) { if (it == 0) 0x04 else it.toByte() }
    private val authSecret = ByteArray(WEB_PUSH_AUTH_SECRET_BYTES) { (it + 1).toByte() }
    private val unknownTags = listOf(WireExtension(0x4000, byteArrayOf(7, 9)))

    private fun unifiedPush() =
        PushTarget.UnifiedPush("https://ntfy.sh/upAbCdEf?up=1", p256Point, authSecret)

    /** A SET_DEVICE_SERVICES body written by hand: the kind byte, the count, then each (kind, body) entry. */
    private fun rawDeviceServices(vararg entries: Pair<Byte, ByteArray>, count: Int = entries.size): ByteArray {
        val writer = ByteWriter(64)
        writer.writeByte(GlobalEventKind.SET_DEVICE_SERVICES.wireValue)
        writer.writeByte(count)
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

    private val gatewayKind: Byte = DeviceService.PushGateway.KIND
    private val unknownKind: Byte = 77

    // --- SetDeviceServices

    @Test
    fun setDeviceServices_pushGateway_roundTrips() {
        val original = GlobalEventPayload.SetDeviceServices(listOf(DeviceService.PushGateway(fcmConfig)))

        val decoded = GlobalEventPayload.decode(original.encode())

        assertEquals(original, decoded)
        assertContentEquals(original.encode(), decoded.encode())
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
        val gateway = DeviceService.PushGateway(fcmConfig)
        val bytes = rawDeviceServices(gatewayKind to gateway.encodeBody(), unknownKind to byteArrayOf(9, 8, 7))

        val decoded = GlobalEventPayload.decode(bytes)

        assertIs<GlobalEventPayload.SetDeviceServices>(decoded)
        assertEquals(gateway, decoded.services[0])
        val unknown = assertIs<DeviceService.Unknown>(decoded.services[1])
        assertEquals(unknownKind, unknown.kindWire)
        assertContentEquals(byteArrayOf(9, 8, 7), unknown.encodeBody())
        assertContentEquals(bytes, decoded.encode())
    }

    @Test
    fun setDeviceServices_twoEntriesOfOneKind_refused() {
        val body = DeviceService.PushGateway(fcmConfig).encodeBody()
        fun ice(url: String) = DeviceService.IceServer(listOf(url), null, null)

        assertEveryRefused(
            "two gateways on the wire" to {
                GlobalEventPayload.decode(rawDeviceServices(gatewayKind to body, gatewayKind to body))
            },
            "two of an unknown kind on the wire" to {
                GlobalEventPayload.decode(
                    rawDeviceServices(unknownKind to byteArrayOf(1), unknownKind to byteArrayOf(2)),
                )
            },
            "two gateways" to {
                GlobalEventPayload.SetDeviceServices(
                    listOf(DeviceService.PushGateway(fcmConfig), DeviceService.PushGateway(fcmConfig.copy(projectId = "other"))),
                )
            },
            "two ICE servers" to {
                GlobalEventPayload.SetDeviceServices(
                    listOf(ice("stun:relay.example:3478"), ice("stun:other.example:3478")),
                )
            },
        )
    }

    @Test
    fun setDeviceServices_overBoundCountOrBody_refused() {
        val entries = Array(DeviceService.MAX_SERVICES + 1) { (it + 10).toByte() to byteArrayOf() }

        assertEveryRefused(
            "one entry too many" to { GlobalEventPayload.decode(rawDeviceServices(*entries)) },
            "a count past the bound, no entries" to {
                GlobalEventPayload.decode(rawDeviceServices(count = DeviceService.MAX_SERVICES + 1))
            },
            "count 255" to {
                GlobalEventPayload.decode(rawDeviceServices(gatewayKind to byteArrayOf(), count = 255))
            },
            "over-bound body" to {
                GlobalEventPayload.decode(rawDeviceServices(unknownKind to ByteArray(DeviceService.MAX_BODY_BYTES + 1)))
            },
            "one service too many at construction" to {
                GlobalEventPayload.SetDeviceServices(entries.map { (kind, body) -> DeviceService.Unknown(kind, body) })
            },
        )
    }

    // --- PushGateway

    @Test
    fun pushGateway_bodyWithUnknownExtensions_roundTripsByteForByte() {
        val extensionBlock = byteArrayOf(0, 1, 0x40, 0x00, 0, 2, 7, 9)
        val body = DeviceService.PushGateway(fcmConfig).encodeBody() + extensionBlock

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
            PushTarget.Fcm(PROJECT, "f".repeat(142)),
            unifiedPush(),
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
        val bytes = rawPushTarget(kind = 9, body = byteArrayOf(5, 6, 7))

        val decoded = GlobalEventPayload.decode(bytes)

        assertIs<GlobalEventPayload.SetPushTarget>(decoded)
        val unknown = assertIs<PushTarget.Unknown>(decoded.target)
        assertEquals(9.toByte(), unknown.kindWire)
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
            GlobalEventPayload.decode(rawPushTarget(kind = 9, body = ByteArray(MAX_PUSH_TARGET_BYTES + 1)))
        }
        assertFailsWith<IllegalArgumentException> { PushTarget.Unknown(9, ByteArray(MAX_PUSH_TARGET_BYTES + 1)) }
    }

    @Test
    fun fcmTarget_blankOrOverBoundToken_refused() {
        assertFailsWith<IllegalArgumentException> { PushTarget.Fcm(PROJECT, " ") }
        assertFailsWith<IllegalArgumentException> { PushTarget.Fcm("", "token") }
        val tooLong = "t".repeat(MAX_PUSH_TOKEN_BYTES + 1)
        assertFailsWith<IllegalArgumentException> { PushTarget.Fcm(PROJECT, tooLong) }
        val writer = ByteWriter(MAX_PUSH_TOKEN_BYTES * 2)
        writer.writeString(PROJECT)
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
        val fcm = PushTarget.Fcm(PROJECT, token).toString()
        val webPush = unifiedPush().toString()

        assertFalse(token in fcm, fcm)
        assertFalse("ntfy.sh" in webPush, webPush)
        assertTrue(PROJECT in fcm, fcm)
    }

    private companion object {
        const val PROJECT = "network-push"
    }

    // --- Alert

    @Test
    fun pushTargetAlert_roundTrips_andPrintsNoEndpoint() {
        val target = PushTarget.Alert("https://push.example/KEY?title=YapYap")

        assertEquals(target, PushTarget.decode(PushTargetKind.ALERT.wireValue, target.encodeBody()))
        assertFalse("push.example" in target.toString())
    }

    @Test
    fun pushTargetAlert_badEndpointOrTrailingBytes_refused() {
        for (endpoint in listOf("", "http://push.example/KEY", "https://" + "e".repeat(MAX_PUSH_ENDPOINT_BYTES))) {
            assertFailsWith<IllegalArgumentException> { PushTarget.Alert(endpoint) }
        }
        val body = PushTarget.Alert("https://push.example/KEY").encodeBody()
        assertFailsWith<IllegalArgumentException> { PushTarget.decode(PushTargetKind.ALERT.wireValue, body + byteArrayOf(0)) }
    }
}
