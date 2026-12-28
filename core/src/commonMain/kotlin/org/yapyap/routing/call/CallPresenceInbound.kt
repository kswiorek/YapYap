package org.yapyap.routing.call

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SystemPayload
import kotlin.uuid.Uuid

/** The inbound face of [CallPresenceService]: what the system handler hands up from a device. */
internal interface CallPresenceInbound {
    /** A device sent call [presence]; resolved to its account and handle, or dropped when the device is unknown. */
    suspend fun onCallPresence(source: PeerId, presence: SystemPayload.CallPresence)

    /** [source] ACKed our packet [packetId]; ignored unless it is call presence sent for a ringing call. */
    suspend fun onAck(source: PeerId, packetId: Uuid)

    /** A device logged off; it left every call it was in. */
    suspend fun onLogOff(source: PeerId)
}
