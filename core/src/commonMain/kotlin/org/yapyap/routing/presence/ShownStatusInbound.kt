package org.yapyap.routing.presence

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.ShownStatus
import kotlin.time.Instant

/** The inbound face of [ShownStatusService]: what the system handler hands up from a device. */
internal interface ShownStatusInbound {
    /** [source] said its [status] at [sentAt], by its own clock. */
    suspend fun onShownStatus(source: PeerId, status: ShownStatus, sentAt: Instant)

    /** [source] logged off at [sentAt], by its own clock, which ends its status at once. */
    suspend fun onLogOff(source: PeerId, sentAt: Instant)
}
