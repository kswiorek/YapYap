package org.yapyap.orchestrator.runtime.call

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.sync.audienceOf
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.router.MessageCarrier

/** Where [DefaultCallService] logs this device's own joins and leaves (docs/modules/av/design.md §6.1). */
internal fun interface CallLog {
    /** Logs a join or leave; [boundary] is "first" for a join and "last" for a leave: the writer saw nobody else. */
    suspend fun write(roomId: RoomId, change: CallChange, boundary: Boolean)
}

/**
 * Writes this device's own `Call` nodes (docs/modules/av/design.md §6.1): appends one to the room's history and
 * pushes it to the room's members, the local account's other devices included; the pull path delivers it
 * regardless. [appended] tells the room windows, which learn about our own appends only from their author.
 */
internal class CallLogWriter(
    private val dagEngine: DagEngine,
    private val roomRepository: RoomRepository,
    private val messageCarrier: MessageCarrier,
) : CallLog {
    private val appendedFlow = MutableSharedFlow<DagPayload.Call>(extraBufferCapacity = 64)
    val appended: Flow<DagPayload.Call> = appendedFlow.asSharedFlow()

    override suspend fun write(roomId: RoomId, change: CallChange, boundary: Boolean) {
        val payload = try {
            dagEngine.append(roomId, MessageDraft.Call(change, boundary)) as DagPayload.Call
        } catch (e: DagException) {
            AppLog.warn(
                LogComponent.CALLS,
                LogEvent.APPEND_REFUSED,
                "Call log entry not written",
                mapOf("roomId" to roomId, "reason" to e.message),
            )
            return
        }
        appendedFlow.emit(payload)
        val members = roomRepository.membersOfRoom(roomId)
        coroutineScope {
            members.map { member -> async { messageCarrier.sendMessage(member, payload, audienceOf(payload)) } }.awaitAll()
        }
    }
}
