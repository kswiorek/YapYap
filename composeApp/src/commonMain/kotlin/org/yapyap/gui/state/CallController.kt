package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.JoinResult
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_failed
import yapyap.composeapp.generated.resources.call_refused_not_member
import yapyap.composeapp.generated.resources.call_refused_room_gone

/**
 * The shell's calls: the live calls, the one this device is in and the rooms ringing here, straight from
 * `runtime.calls`, plus the user's call actions. Refusals and failures become toasts; nothing is thrown
 * into composition.
 */
class CallController(
    private val scope: CoroutineScope,
    private val calls: CallService,
    private val onError: (String) -> Unit,
) {
    val live: StateFlow<Map<RoomId, RoomCall>> = calls.calls
    val current: StateFlow<CurrentCall?> = calls.current
    val ringing: StateFlow<Set<RoomId>> = calls.ringing

    /** Starts the room's call, or joins it when it is live; the current call is left first. */
    fun join(roomId: RoomId) = act {
        when (val result = calls.join(roomId)) {
            JoinResult.Joined -> Unit
            is JoinResult.Refused -> onError(
                getString(
                    when (result.reason) {
                        JoinRefusal.NOT_MEMBER -> Res.string.call_refused_not_member
                        JoinRefusal.ROOM_GONE -> Res.string.call_refused_room_gone
                    },
                ),
            )
        }
    }

    fun leave() = act { calls.leave() }

    fun decline(roomId: RoomId) = act { calls.decline(roomId) }

    fun toggleMute() = act { calls.setMuted(!(current.value?.self?.muted ?: false)) }

    fun toggleDeafen() = act { calls.setDeafened(!(current.value?.self?.deafened ?: false)) }

    private fun act(block: suspend () -> Unit) {
        scope.launch {
            if (runGuarded { block() }.isFailure) onError(getString(Res.string.call_failed))
        }
    }
}
