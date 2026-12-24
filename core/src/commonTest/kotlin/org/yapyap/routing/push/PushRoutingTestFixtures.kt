package org.yapyap.routing.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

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
    routerConfig: RouterConfig = RouterConfig(),
    /** The routing clock instead of [clock], such as one that follows the test scheduler. */
    time: Clock? = null,
) {
    val clock = FakeClock(epochSeconds(10_000L))
    val tor = RecordingTorTransport()
    val webRtc = RecordingWebRtcTransport()

    /** The devices with a Tor endpoint, which counts as linked. */
    val torByPeer = mutableMapOf(OTHER_GATEWAY_DEVICE to OTHER_GATEWAY_ENDPOINT)
    val identity = FakeIdentityResolverForRouter(
        localDevice = DeviceIdentity(
            deviceId = LOCAL_DEVICE,
            signingKey = SigningPublicKey(byteArrayOf(1)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
        ),
        peersByAccount = mapOf(
            AccountId("push-local-account") to listOf(LOCAL_DEVICE, OWN_PHONE_DEVICE, OWN_DESKTOP_DEVICE),
            AccountId("push-sender-account") to listOf(SENDER_DEVICE),
            PHONE_ACCOUNT to listOf(
                PHONE_DEVICE, SECOND_PHONE_DEVICE, THIRD_PHONE_DEVICE, DESKTOP_DEVICE, RELAY_DEVICE,
            ),
            AccountId("push-gateway-account") to listOf(OTHER_GATEWAY_DEVICE),
        ),
        torByPeer = torByPeer,
        deviceStatuses = deviceStatuses,
        localAccount = AccountId("push-local-account"),
    )
    val config: RouterConfig = routerConfig
    val ctx: RoutingContext = testRoutingContext(
        identity = identity,
        tor = tor,
        webRtc = webRtc,
        clock = time ?: clock,
        routerConfig = routerConfig,
        protections = PassthroughFakeEnvelopeProtectionService(),
    )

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

/**
 * Runs the test scheduler until [condition] holds. Between runs it waits a little real time, since the key parsing
 * may finish off the test scheduler.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.settleUntil(condition: () -> Boolean) {
    repeat(500) {
        runCurrent()
        if (condition()) return
        withContext(Dispatchers.Default) { delay(10.milliseconds) }
    }
    fail("Condition not reached")
}
