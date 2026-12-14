package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.CallSink
import org.yapyap.gui.session.RingingCall
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_empty_title
import yapyap.composeapp.generated.resources.room_unknown_user

/**
 * Hands the calls to the platform's [sink]: the first ringing call while the window is not focused (the in-app dialog
 * rings otherwise), and the call this device is in. Clears both when it stops, with the node. One per running node:
 * [YapSession] starts it.
 */
class CallNotifier(
    private val scope: CoroutineScope,
    private val ringing: StateFlow<Set<RoomId>>,
    private val live: StateFlow<Map<RoomId, RoomCall>>,
    private val current: StateFlow<CurrentCall?>,
    private val accounts: StateFlow<List<AccountView>>,
    private val localAccount: StateFlow<AccountView?>,
    private val rooms: StateFlow<List<RoomDetails>>,
    private val windowFocused: StateFlow<Boolean>,
    private val sink: CallSink,
) {
    constructor(scope: CoroutineScope, runtime: OrchestratorRuntime, session: YapSession) : this(
        scope = scope,
        ringing = runtime.calls.ringing,
        live = runtime.calls.calls,
        current = runtime.calls.current,
        accounts = runtime.identity.accounts,
        localAccount = runtime.identity.localAccount,
        rooms = runtime.rooms.rooms,
        windowFocused = session.windowFocused,
        sink = session.callSink,
    )

    fun start() {
        scope.launch {
            try {
                combine(ringing, live, windowFocused, accounts, rooms) { ringing, live, focused, _, _ ->
                    val roomId = ringing.firstOrNull()?.takeUnless { focused } ?: return@combine null
                    val caller = live[roomId]?.participants?.firstOrNull()?.account
                    val names = names()
                    RingingCall(roomId, title(roomId), caller?.let(names::get) ?: getString(Res.string.room_unknown_user))
                }.distinctUntilChanged().collect { sink.ring(it) }
            } finally {
                sink.ring(null)
            }
        }
        scope.launch {
            try {
                combine(current, accounts, rooms) { call, _, _ -> call?.let { ActiveCall(it.roomId, title(it.roomId)) } }
                    .distinctUntilChanged()
                    .collect { sink.inCall(it) }
            } finally {
                sink.inCall(null)
            }
        }
    }

    private fun names() = accounts.value.associate { it.accountId to it.displayName }

    private suspend fun title(roomId: RoomId): String {
        val details = rooms.value.firstOrNull { it.roomId == roomId }
        return details?.let { roomTitle(it, names(), localAccount.value?.accountId) }.orEmpty()
            .ifBlank { getString(Res.string.room_empty_title) }
    }
}
