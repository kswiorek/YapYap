package org.yapyap.wiring

import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.protocol.DeviceType
import org.yapyap.routing.router.RouterConfig
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig

// Hot-reloadable: ConfigStore derives it and hands each layer its piece as a StateFlow.
internal data class RuntimeConfig(
    val tor: TorBackendConfig = TorBackendConfig(),
    val webRtc: WebRtcBackendConfig = WebRtcBackendConfig(),
    val router: RouterConfig = RouterConfig(),
    val crypto: CryptoSessionConfig = CryptoSessionConfig(),
    val orchestrator: OrchestratorConfig = OrchestratorConfig(),
    val networkPolicy: NetworkPolicyConfig = NetworkPolicyConfig(),
    val releaseFeed: ReleaseFeedConfig = ReleaseFeedConfig(),
)

/**
 * The defaults the settings apply onto, which differ only by device type: a phone does not relay for others until
 * its user turns it on, since holding and forwarding other devices' traffic costs battery and mobile data. It forwards
 * no UnifiedPush wakes either, for the same reason.
 */
internal fun runtimeDefaultsFor(deviceType: DeviceType): RuntimeConfig = when (deviceType) {
    DeviceType.ANDROID, DeviceType.APPLE -> RuntimeConfig(router = RouterConfig(relayForOthers = false, forwardUnifiedPush = false))
    DeviceType.DESKTOP, DeviceType.HEADLESS -> RuntimeConfig()
}
