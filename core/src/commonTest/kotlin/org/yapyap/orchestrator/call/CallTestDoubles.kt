package org.yapyap.orchestrator.call

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.orchestrator.runtime.call.CallLog
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallInbound

/** One `sendPresence` call as the carrier received it. */
internal data class SentPresence(val targets: Set<AccountId>, val presence: SystemPayload.CallPresence)

/** Call carrier that records every send and lets a test push inbound presence into the service. */
internal class RecordingCallCarrier : CallCarrier {
    private val events = MutableSharedFlow<CallInbound>(extraBufferCapacity = 64)
    override val inbound: Flow<CallInbound> = events

    val sends = mutableListOf<SentPresence>()

    suspend fun emit(event: CallInbound) {
        events.emit(event)
    }

    override suspend fun sendPresence(targets: Collection<AccountId>, presence: SystemPayload.CallPresence) {
        sends += SentPresence(targets.toSet(), presence)
    }
}

/** One call log entry this device wrote. */
internal data class LoggedCall(val roomId: RoomId, val change: CallChange, val boundary: Boolean)

/** Call log that records what the service writes. */
internal class RecordingCallLog : CallLog {
    val entries = mutableListOf<LoggedCall>()

    override suspend fun write(roomId: RoomId, change: CallChange, boundary: Boolean) {
        entries += LoggedCall(roomId, change, boundary)
    }
}

/** A well-formed 64-hex-char device id for test device [n]. */
internal fun deviceIdOf(n: Int): PeerId = PeerId(n.toString(16).padStart(64, '0'))
