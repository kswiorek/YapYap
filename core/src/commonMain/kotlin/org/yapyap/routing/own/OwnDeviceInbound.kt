package org.yapyap.routing.own

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SystemPayload
import kotlin.time.Instant

/** The inbound face of [OwnDeviceService]: what the system handler hands up from a device. */
internal interface OwnDeviceInbound {
    /** [source] sent its [state] at [sentAt], by its own clock. Ignored from a device of any other account. */
    suspend fun onOwnDeviceState(source: PeerId, state: SystemPayload.OwnDeviceState, sentAt: Instant)

    /** [source] logged off at [sentAt], by its own clock, so its user is no longer active there. */
    suspend fun onOwnDeviceLogOff(source: PeerId, sentAt: Instant)
}
