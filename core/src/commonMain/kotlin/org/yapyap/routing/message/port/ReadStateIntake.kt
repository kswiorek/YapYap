package org.yapyap.routing.message.port

import org.yapyap.protocol.envelopes.ReadStatePayload

/**
 * Where read state from another device of the local account goes, supplied from above the router: what the account has
 * read is orchestrator knowledge. Called synchronously during inbound handling, so the packet is ACKed only once the
 * state is stored. The router passes on the account's own state only.
 */
internal interface ReadStateIntake {
    suspend fun receive(state: ReadStatePayload)
}
