package org.yapyap.routing.push

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.time.Clock

internal val LOCAL_DEVICE = PeerId("pushlocaldevice")
internal val SENDER_DEVICE = PeerId("pushsenderdevice")
internal val PHONE_DEVICE = PeerId("pushphonedevice")
internal val SECOND_PHONE_DEVICE = PeerId("pushsecondphonedevice")
internal val THIRD_PHONE_DEVICE = PeerId("pushthirdphonedevice")
internal val OTHER_GATEWAY_DEVICE = PeerId("pushothergatewaydevice")
internal val DESKTOP_DEVICE = PeerId("pushdesktopdevice")
internal val RELAY_DEVICE = PeerId("pushrelaydevice")

/** The other devices of this device's own account. */
internal val OWN_PHONE_DEVICE = PeerId("pushownphonedevice")
internal val OWN_DESKTOP_DEVICE = PeerId("pushowndesktopdevice")
internal val STRANGER_DEVICE = PeerId("pushstrangerdevice")

/** The account of [PHONE_DEVICE] and its other phones, desktop and relay. */
internal val PHONE_ACCOUNT = AccountId("push-phone-account")

internal val OTHER_GATEWAY_ENDPOINT = TorEndpoint(onionAddress = "othergateway.onion", port = 80)

/** A WebPush key pair's public point and auth secret in the right shapes; nothing decrypts with them here. */
internal fun unifiedPushTarget(
    endpoint: String = "https://push.example/up/one",
): PushTarget.UnifiedPush = PushTarget.UnifiedPush(
    endpointUrl = endpoint,
    p256dhPublicKey = ByteArray(65) { if (it == 0) 4 else it.toByte() },
    authSecret = ByteArray(16) { it.toByte() },
)

/**
 * A routing world for the push components: this device, a sender, a second gateway, and an account with
 * three phones, a desktop and a relay; this device's own account has a phone and a desktop more. Only
 * [OTHER_GATEWAY_DEVICE] has a Tor endpoint, so it is the only peer with a link; a phone gets one through [openLink].
 */
internal class PushTestWorld(
    deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
    val config: RouterConfig = RouterConfig(),
    /** The routing clock instead of [clock], such as one that follows the test scheduler. */
    time: Clock? = null,
) {
    val clock = FakeClock(epochSeconds(10_000L))
    private val routingClock = time ?: clock
    val tor = RecordingTorTransport()
    val webRtc = RecordingWebRtcTransport()
    val identity = FakeIdentities(
        localDeviceId = LOCAL_DEVICE,
        localAccountId = AccountId("push-local-account"),
        devices = mapOf(
            AccountId("push-local-account") to listOf(LOCAL_DEVICE, OWN_PHONE_DEVICE, OWN_DESKTOP_DEVICE),
            AccountId("push-sender-account") to listOf(SENDER_DEVICE),
            PHONE_ACCOUNT to listOf(
                PHONE_DEVICE, SECOND_PHONE_DEVICE, THIRD_PHONE_DEVICE, DESKTOP_DEVICE, RELAY_DEVICE,
            ),
            AccountId("push-gateway-account") to listOf(OTHER_GATEWAY_DEVICE),
        ),
        torEndpoints = mapOf(OTHER_GATEWAY_DEVICE to OTHER_GATEWAY_ENDPOINT),
    ).also { it.deviceStatuses += deviceStatuses }
    val ctx: RoutingContext = testRoutingContext(
        identity = identity,
        tor = tor,
        webRtc = webRtc,
        clock = routingClock,
        routerConfig = config,
    )

    /**
     * The router's kernel over this world, for a test that needs the outbox or the system sender. It has its own
     * [RoutingContext], so such a test uses the kernel's and not [ctx].
     */
    fun kernel(stores: TestStores) = KernelHarness(identity, stores, tor, webRtc, routingClock, config)

    /** Brings a WebRTC link to [peer] up the way the real transport does: channel open, then CONNECTED. */
    fun openLink(peer: PeerId) {
        webRtc.simulateEnvelopeChannelOpen(peer)
        webRtc.setSessionState(WebRtcSessionState(peer, WebRtcSessionPhase.CONNECTED))
    }

    fun closeLink(peer: PeerId) {
        webRtc.simulateEnvelopeChannelClosed(peer)
        webRtc.setSessionState(WebRtcSessionState(peer, WebRtcSessionPhase.CLOSED))
    }
}
