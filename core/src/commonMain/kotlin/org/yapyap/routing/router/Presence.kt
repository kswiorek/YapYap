package org.yapyap.routing.router

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.TorEndpoint

/** What the other accounts show and what this device shows them, and its own connectivity and address. */
internal interface Presence {
    /**
     * What each other account shows, from what its devices say; relays don't count, and one that isn't in it is offline.
     * For display only: it doesn't tell whether an account can be reached. Reported per account, never per device. The
     * local account is not in it.
     */
    val accountStatuses: Flow<Map<AccountId, ShownStatus>>

    /** Says to the devices of all other accounts that this device's user is [status], until it is called again. */
    fun show(status: ShownStatus)

    /**
     * This device's own connectivity, folded from the transports' health (network, Tor bootstrap,
     * onion publication, automatic recovery). Device-local. Transport types stop here.
     */
    val localTransportStatus: StateFlow<LocalTransportStatus>

    /**
     * Whether this device can hold direct (WebRTC) links on its current network, from the WebRTC
     * transport's reachability probe. Device-local.
     */
    val directLinkStatus: StateFlow<DirectLinkStatus>

    /** What this device is busy with, for a shell that stops the node once it is idle. Device-local. */
    val activity: StateFlow<NodeActivity>

    /**
     * Our own onion endpoint, as Tor published it on [Router.start]. The orchestrator puts it in
     * invites, intros and its own AddDevice, the one place it handles an address (bootstrap).
     * Throws before [Router.start].
     */
    fun localTorEndpoint(): TorEndpoint

    /**
     * Announces this device to the network: opens links to every peer now (instead of waiting
     * for their backoff) and pings them, so they learn we are up and exchange frontiers with us.
     *
     * Its mechanism is pure liveness, apart from what the user is shown as ([show]) — the frontier exchange
     * is a side effect of the ping; consuming the frontiers is the message pull path's business.
     *
     * The orchestrator calls this once, after the subsystems that consume
     * [MessageCarrier.frontiers] are running. Idempotent and best-effort: failures to individual
     * peers are swallowed. Returns once the pings are handed to the transport.
     */
    suspend fun announceOnline()
}
