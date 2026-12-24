package org.yapyap.orchestrator.runtime.hosting

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * The services this device hosts for the network: a STUN or TURN server (docs/modules/headless/plan.md §9.2) and a push gateway
 * (docs/modules/mobile/push-notifications.md §2). They live in `services.toml` in the data directory, which its owner may edit
 * as well; this device publishes what the file says as soon as the network has confirmed it.
 *
 * A mutator checks first and then writes the file. A refusal is a value and leaves the file as it was; infrastructure
 * failures throw.
 */
public interface HostingService {
    /**
     * What is set up, without the push gateway's key; null until the file has been read. While it can't be read, this is
     * what it last said, and what the network is still offered.
     */
    public val services: StateFlow<HostedServicesView?>

    /** False while the file can't be read, which refuses every change ([HostingRefusal.FileUnreadable]). */
    public val fileReadable: StateFlow<Boolean>

    /** Offers [server] to the network, in place of the one offered before. */
    public suspend fun setIceServer(server: HostedIceServer): Outcome<HostingRefusal>

    /** Offers no STUN or TURN server any more. */
    public suspend fun removeIceServer(): Outcome<HostingRefusal>

    /**
     * Pushes through FCM for the phones registered under the Firebase project [config] names, with the service-account
     * key file [serviceAccountJson]. Google is asked first whether that key may, without pushing anything.
     */
    public suspend fun setPushGateway(config: FcmClientConfig, serviceAccountJson: String): Outcome<HostingRefusal>

    /** Stops pushing through FCM and deletes the key. */
    public suspend fun removePushGateway(): Outcome<HostingRefusal>
}
