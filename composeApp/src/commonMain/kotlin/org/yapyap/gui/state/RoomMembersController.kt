package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.room.RoomEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.create_failed
import yapyap.composeapp.generated.resources.room_action_failed
import yapyap.composeapp.generated.resources.room_add_grant_failed
import yapyap.composeapp.generated.resources.room_add_partial
import yapyap.composeapp.generated.resources.room_added
import yapyap.composeapp.generated.resources.room_admin_granted
import yapyap.composeapp.generated.resources.room_admin_revoked
import yapyap.composeapp.generated.resources.room_removed
import yapyap.composeapp.generated.resources.toast_leave_failed

/**
 * Room-level actions of the shell: create a room, leave one, add members and manage them. Every
 * outcome ends in a toast through [notify]; infrastructure failures show a fixed message, refusals
 * show their [RefusalText].
 */
class RoomMembersController(
    private val scope: CoroutineScope,
    private val runtime: OrchestratorRuntime,
    private val notify: (String, ToastKind) -> Unit,
) {
    private val _creating = MutableStateFlow(false)

    /** True while a create-room call is in flight; the create dialog disables its confirm on it. */
    val creating: StateFlow<Boolean> = _creating.asStateFlow()

    /** Creates a room; an unnamed one stays unnamed (the list shows the participants). [onCreated] gets its id. */
    fun createRoom(name: String, members: Set<AccountId>, onCreated: (RoomId) -> Unit) {
        if (!_creating.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                val result = runGuarded { runtime.rooms.createRoom(name, members) }.getOrElse {
                    notifyFailure(Res.string.create_failed)
                    return@launch
                }
                when (result) {
                    is CreateResult.Created -> onCreated(result.value)
                    is CreateResult.Refused ->
                        notify(RefusalText.createRoom(result.reason), ToastKind.Error)
                }
            } finally {
                _creating.value = false
            }
        }
    }

    /** Leaves [roomId], handing ownership to [successor] when the local account owns it. [onLeft] runs once it is published. */
    fun leaveRoom(roomId: RoomId, successor: AccountId?, onLeft: () -> Unit) {
        scope.launch {
            val outcome = runGuarded { runtime.rooms.leaveRoom(roomId, successor) }.getOrElse {
                notifyFailure(Res.string.toast_leave_failed)
                return@launch
            }
            when (outcome) {
                is Outcome.Published -> onLeft()
                is Outcome.Refused -> notify(RefusalText.roomEvent(outcome.reason), ToastKind.Error)
            }
        }
    }

    fun grantAdmin(roomId: RoomId, target: AccountId) =
        runOp(Res.string.room_admin_granted) { runtime.rooms.grantAdmin(roomId, target) }

    fun revokeAdmin(roomId: RoomId, target: AccountId) =
        runOp(Res.string.room_admin_revoked) { runtime.rooms.revokeAdmin(roomId, target) }

    fun removeMember(roomId: RoomId, target: AccountId) =
        runOp(Res.string.room_removed) { runtime.rooms.removeMember(roomId, target) }

    /**
     * Adds every account in [picked], then grants admin where the role says so (there is no
     * add-with-role call), and reports the counts honestly: all done, partial, or none.
     */
    fun addMembers(roomId: RoomId, picked: Map<AccountId, RoomMemberRole>) {
        scope.launch {
            var added = 0
            var grantFailed = 0
            var firstAddProblem: String? = null
            var firstGrantProblem: String? = null
            for ((id, role) in picked) {
                val addProblem = problemOf { runtime.rooms.addMember(roomId, id) }
                if (addProblem != null) {
                    firstAddProblem = firstAddProblem ?: addProblem
                    continue
                }
                added++
                if (role == RoomMemberRole.ADMIN) {
                    val grantProblem = problemOf { runtime.rooms.grantAdmin(roomId, id) }
                    if (grantProblem != null) {
                        grantFailed++
                        firstGrantProblem = firstGrantProblem ?: grantProblem
                    }
                }
            }
            val total = picked.size
            when {
                added == total && grantFailed == 0 ->
                    notify(getString(Res.string.room_added), ToastKind.Success)

                added == 0 -> notify(firstAddProblem ?: getString(Res.string.room_action_failed), ToastKind.Error)

                grantFailed > 0 -> notify(
                    getString(
                        Res.string.room_add_grant_failed,
                        added,
                        total,
                        firstGrantProblem ?: getString(Res.string.room_action_failed),
                    ),
                    ToastKind.Error,
                )

                else -> notify(getString(Res.string.room_add_partial, added, total), ToastKind.Info)
            }
        }
    }

    /** Null when [op] published; otherwise the user-facing reason it did not. */
    private suspend fun problemOf(op: suspend () -> Outcome<RoomEventRefusal>): String? =
        when (val outcome = runGuarded { op() }.getOrElse { return getString(Res.string.room_action_failed) }) {
            is Outcome.Published -> null
            is Outcome.Refused -> RefusalText.roomEvent(outcome.reason)
        }

    private fun runOp(success: StringResource, op: suspend () -> Outcome<RoomEventRefusal>) {
        scope.launch {
            val problem = problemOf(op)
            if (problem == null) notify(getString(success), ToastKind.Success) else notify(problem, ToastKind.Error)
        }
    }

    private suspend fun notifyFailure(message: StringResource) = notify(getString(message), ToastKind.Error)
}
