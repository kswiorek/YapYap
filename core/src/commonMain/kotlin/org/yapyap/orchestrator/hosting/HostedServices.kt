package org.yapyap.orchestrator.hosting

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig

/** The services this device's owner set up for the network, with the secrets each needs. */
internal data class HostedServices(
    val iceServer: DeviceService.IceServer? = null,
    val pushGateway: HostedPushGateway? = null,
) {
    /** What the network is told: [pushGateway] without its key. Ordered by kind, as the chain's list is read back. */
    val offered: List<DeviceService>
        get() = listOfNotNull(iceServer, pushGateway?.let { DeviceService.PushGateway(it.fcm) })

    /** Leaves out the secrets. */
    override fun toString(): String = "HostedServices(iceServer=${iceServer?.urls}, pushGateway=$pushGateway)"
}

/**
 * The Firebase project this device pushes to phones for.
 *
 * @property serviceAccountJson the key file Google issues, which may push for the project: a secret that stays here.
 */
internal data class HostedPushGateway(val fcm: FcmClientConfig, val serviceAccountJson: String) {
    /** Leaves out the key, which is a secret. */
    override fun toString(): String = "HostedPushGateway(fcm=$fcm)"
}

/**
 * This device's [HostedServices] as its services file holds them (docs/modules/headless/plan.md §9.2): the one place they are
 * read from, whether the app wrote the file or the owner did.
 */
internal interface HostedServicesStore {
    /**
     * What the file says, live. A file that isn't there means no services. One that can't be read says nothing about
     * what its owner wants: the last good services stay, and null stands for a file not read since start.
     */
    val services: StateFlow<HostedServices?>

    /** False while the file can't be read, and [services] may be older than it. */
    val fileReadable: StateFlow<Boolean>

    /**
     * Writes what [change] makes of the services in the file now, and returns true. False when that file can't be
     * read: writing would lose what else it holds.
     */
    suspend fun update(change: (HostedServices) -> HostedServices): Boolean
}
