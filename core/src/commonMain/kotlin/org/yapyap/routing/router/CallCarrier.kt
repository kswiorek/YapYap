package org.yapyap.routing.router

import kotlinx.coroutines.flow.Flow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.SystemPayload

/**
 * Call presence between devices (docs/av/design.md §4.2–§4.3). The router fans it out per account and
 * hands it up per sending device, keyed by an opaque [CallHandle]; it carries the room id and never
 * interprets it. Presence is soft state: only open links carry it, nothing is dialed, stored or relayed.
 */
internal interface CallCarrier {
    /** Presence received from other devices, and devices that logged off (which left every call). */
    val inbound: Flow<CallInbound>

    /**
     * Sends [presence] to every device of [targets] that has an open link, the local account's other
     * devices included; never to this device. Devices without a link are skipped: presence that waits
     * would be stale on arrival, and the link-up snapshot ([CallPresenceSnapshotProvider]) catches them up.
     */
    suspend fun sendPresence(targets: Collection<AccountId>, presence: SystemPayload.CallPresence)
}
