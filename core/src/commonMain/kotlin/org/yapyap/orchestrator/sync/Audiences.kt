package org.yapyap.orchestrator.sync

import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.router.Audience

/**
 * Which devices a pushed node reaches: the global chain goes to every device, relays included; a room's nodes to
 * the devices people use (docs/modules/headless/plan.md §5). The one place a send's audience is chosen.
 */
internal fun audienceOf(payload: DagPayload): Audience =
    if (payload.roomId == RoomId.GLOBAL) Audience.EVERYONE else Audience.USERS
