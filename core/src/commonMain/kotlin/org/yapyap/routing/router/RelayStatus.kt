package org.yapyap.routing.router

/** What this device holds and has delivered as a relay of other devices' messages. Files are not counted. */
public data class RelayStatus(
    /** Messages waiting for their device to come online. */
    val heldMessages: Long,
    val heldBytes: Long,
    /** Messages their device confirmed since this node started. */
    val deliveredMessages: Long,
)
