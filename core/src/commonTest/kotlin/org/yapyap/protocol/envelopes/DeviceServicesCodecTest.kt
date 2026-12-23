package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertIs

class DeviceServicesCodecTest {

    private val turn = DeviceService.IceServer(listOf("turn:relay.example:3478", "stun:relay.example:3478"), "user", "secret")

    @Test
    fun setDeviceServices_iceServerAndUnknown_roundTrips() {
        val unknown = DeviceService.Unknown(42, byteArrayOf(1, 2, 3))
        val event = GlobalEventPayload.SetDeviceServices(listOf(turn, unknown))

        val decoded = GlobalEventPayload.decode(event.encode())

        assertEquals(event, decoded)
        assertEquals(event.encode().toList(), decoded.encode().toList())
    }

    @Test
    fun setDeviceServices_emptyList_roundTrips() {
        val event = GlobalEventPayload.SetDeviceServices(emptyList())
        assertEquals(event, GlobalEventPayload.decode(event.encode()))
    }

    @Test
    fun iceServer_withoutCredentials_roundTrips() {
        val stun = DeviceService.IceServer(listOf("stun:relay.example:3478"), null, null)
        assertEquals(stun, DeviceService.decode(stun.kindWire, stun.encodeBody()))
    }

    @Test
    fun decode_unknownKind_keptAsUnknown() {
        val decoded = DeviceService.decode(99, byteArrayOf(7))
        assertIs<DeviceService.Unknown>(decoded)
        assertEquals(listOf<Byte>(7), decoded.encodeBody().toList())
    }

    @Test
    fun iceServer_urlWithAnotherScheme_refused() {
        assertFailsWith<IllegalArgumentException> { DeviceService.IceServer(listOf("http://relay.example"), null, null) }
        assertFailsWith<IllegalArgumentException> { DeviceService.IceServer(emptyList(), null, null) }
    }

    @Test
    fun decode_iceServerBodyWithAnotherScheme_refused() {
        val writer = ByteWriter(32)
        writer.writeByte(1)
        writer.writeString("http://relay.example")
        writer.writeNullableString(null)
        writer.writeNullableString(null)
        assertFailsWith<IllegalArgumentException> { DeviceService.decode(DeviceService.IceServer.KIND, writer.toByteArray()) }
    }

    @Test
    fun decode_moreServicesThanTheBound_refused() {
        val writer = ByteWriter(32)
        writer.writeByte(GlobalEventKind.SET_DEVICE_SERVICES.wireValue)
        writer.writeByte(DeviceService.MAX_SERVICES + 1)
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.decode(writer.toByteArray()) }
    }

    @Test
    fun setDeviceServices_kindTwice_refused() {
        val other = DeviceService.IceServer(listOf("stun:other.example:3478"), null, null)
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.SetDeviceServices(listOf(turn, other)) }
    }

    @Test
    fun usable_onlyForUrlsWebRtcAccepts_withCredentialsForTurn() {
        fun usable(url: String, username: String? = null, credential: String? = null) =
            DeviceService.IceServer(listOf(url), username, credential).usable

        for (url in listOf("stun:relay.example", "stun:10.0.0.1:3478", "stun:[2001:db8::1]:3478")) assertTrue(usable(url), url)
        for (url in listOf("turn:relay.example:3478?transport=udp", "turns:relay.example:5349?transport=tcp")) {
            assertTrue(usable(url, "user", "secret"), url)
            assertFalse(usable(url), url)
            assertFalse(usable(url, "user", ""), url)
        }
        for (url in listOf("stun:", "stun:a b", "stun:relay.example:0", "stun:relay.example:70000", "stun://relay.example", "stun:relay.example:")) {
            assertFalse(usable(url), url)
        }
    }
}
