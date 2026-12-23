package org.yapyap.routing.router

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.TorEndpoint

/** Who is reachable, and this device's own connectivity and address. */
internal interface Presence {
    /**
     * Live set of accounts with at least one currently-online device.
     * Account-level by design: device-level presence (PeerId-keyed) stays
     * inside the router; consumers never learn which device carries an
     * account. The local account is not a member (self-presence is not peer
     * presence); callers that display the local account treat it as online.
     */
    val onlineAccounts: Flow<Set<AccountId>>

    /**
     * What the router knows about reaching each of [accounts], for display only (the roster's
     * "last seen"). Reported per account, never per device; routing decisions stay inside the router.
     */
    suspend fun accountReach(accounts: Collection<AccountId>): Map<AccountId, AccountReach>

    /**
     * The accounts a message waits for whose phones nobody can wake right now: no push provider that reaches them is
     * linked, or all that are have declined. The message still arrives when they next sync. An account whose phone a
     * provider pushed to without the phone showing up is left out, since the phone may just be off. An account leaves the
     * set once a provider takes the push, or the message no longer waits.
     */
    val unwakeableAccounts: StateFlow<Set<AccountId>>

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
     * Presence in the other direction: [onlineAccounts] is what others look like to us, this is
     * us telling them what we look like. Its mechanism is pure liveness — the frontier exchange
     * is a side effect of the ping; consuming the frontiers is the message pull path's business.
     *
     * The orchestrator calls this once, after the subsystems that consume
     * [MessageCarrier.frontiers] are running. Idempotent and best-effort: failures to individual
     * peers are swallowed. Returns once the pings are handed to the transport.
     */
    suspend fun announceOnline()
}
