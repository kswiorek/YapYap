package org.yapyap.routing.router

import kotlin.time.Instant

/**
 * What this node is busy with, for a shell that stops the node once it is idle (a phone in the background,
 * docs/modules/mobile/push-notifications.md §3.2). Device-local.
 *
 * @property linked a link to some peer is open.
 * @property lastPacketAt when something a user would miss last came or went: a message, a sync, file data, a change in
 *   a call. Upkeep (pings, ACKs, the repeats of call presence) doesn't count. To the second; null since the start.
 * @property syncing a missing message is being asked for, or waits to be asked for the first time. One that nobody
 *   reachable could answer waits for its next attempt and doesn't count.
 * @property delivering a message of this device waits for its first ACK, before relays get copies or a phone is woken,
 *   or a phone is being woken for it or for a call. A wake that nobody reachable could give waits for its next attempt
 *   and doesn't count.
 */
public data class NodeActivity(
    val linked: Boolean = false,
    val lastPacketAt: Instant? = null,
    val syncing: Boolean = false,
    val delivering: Boolean = false,
)
