package org.yapyap.routing.call.port

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.SystemPayload

/**
 * This device's own call presence, supplied from above the router: which calls it is in and which
 * accounts may see them are room knowledge. Sent to a device when a link to it comes up, so a device
 * that just came online sees the call at once (docs/modules/av/design.md §4.2).
 */
internal interface CallPresenceSnapshotProvider {
    /** The presence this device announces now to devices of [account]; empty when it is in no call [account] may see. */
    suspend fun callPresenceFor(account: AccountId): List<SystemPayload.CallPresence>
}
