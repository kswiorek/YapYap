package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.prefs.RingHere
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.CallRinger
import org.yapyap.gui.session.CallSink
import org.yapyap.gui.session.RingSound
import org.yapyap.gui.session.RingingCall
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RingOut
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_empty_title
import yapyap.composeapp.generated.resources.room_unknown_user

/**
 * Rings for the first ringing call of a room on the Main list, while [ringsHere]: through the platform's [sink] while the
 * window is not focused (the in-app dialog shows it otherwise), and with [ringer]'s sound wherever the sink makes none,
 * unless notification sounds are off ([sounds]). Hands the sink the call this device is in as well, and plays the dialing
 * tone ([dial]) while our own call rings for others. Ends all of it when it stops, with the node. One per running node:
 * [YapSession] starts it.
 */
class CallNotifier(
    private val scope: CoroutineScope,
    private val ringing: StateFlow<Set<RoomId>>,
    private val answered: StateFlow<RoomId?>,
    private val live: StateFlow<Map<RoomId, RoomCall>>,
    private val current: StateFlow<CurrentCall?>,
    private val accounts: StateFlow<List<AccountView>>,
    private val rooms: StateFlow<List<RoomListItem>>,
    private val windowFocused: StateFlow<Boolean>,
    private val ringsHere: Flow<Boolean>,
    private val sounds: Flow<Boolean>,
    private val sink: CallSink,
    private val ringer: CallRinger,
    private val dial: (on: Boolean) -> Unit,
) {
    constructor(
        scope: CoroutineScope,
        runtime: OrchestratorRuntime,
        session: YapSession,
        rooms: StateFlow<List<RoomListItem>>,
    ) : this(
        scope = scope,
        ringing = runtime.calls.ringing,
        answered = session.callToAnswer,
        live = runtime.calls.calls,
        current = runtime.calls.current,
        accounts = runtime.identity.accounts,
        rooms = rooms,
        windowFocused = session.windowFocused,
        ringsHere = session.ringsHere(runtime),
        sounds = session.prefsController.prefs.map { it.notifications.sound },
        sink = session.callSink,
        ringer = session.callRinger,
        dial = runtime.media::setDialingTone,
    )

    /** The room whose call rings on this device ([roomRingingHere]). */
    private val ringingHere: Flow<RoomId?> = combine(ringing, answered, ringsHere, rooms, accounts) { ringing, answered, here, items, accounts ->
        roomRingingHere(ringing, answered, items, here, accounts.firstOrNull { it.isLocal })
    }.distinctUntilChanged()

    fun start() {
        scope.launch {
            try {
                combine(ringingHere, live, windowFocused, accounts, rooms) { ringing, live, focused, _, _ ->
                    val roomId = ringing?.takeIf { !focused } ?: return@combine null
                    // A call that just ended is gone from here a moment before it stops ringing.
                    val caller = live[roomId]?.participants?.firstOrNull()?.account ?: return@combine null
                    RingingCall(roomId, title(roomId), names()[caller] ?: getString(Res.string.room_unknown_user))
                }.distinctUntilChanged().collect { sink.ring(it) }
            } finally {
                withContext(NonCancellable) { sink.ring(null) }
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
        scope.launch {
            try {
                combine(ringingHere, current, windowFocused, sounds) { ringing, call, focused, sounds ->
                    when {
                        // Answered: the call is ours a moment before it stops ringing.
                        ringing == null || ringing == call?.roomId || !sounds || (sink.ringsAloud && !focused) -> null
                        call != null -> RingSound.CALL_WAITING
                        else -> RingSound.RINGTONE
                    }
                }.distinctUntilChanged().collect { ringer.play(it) }
            } finally {
                ringer.play(null)
            }
        }
        scope.launch {
            try {
                current.map { it?.ringOut == RingOut.RINGING }.distinctUntilChanged().collect { dial(it) }
            } finally {
                dial(false)
            }
        }
    }

    private fun names() = accounts.value.associate { it.accountId to it.displayName }

    private suspend fun title(roomId: RoomId): String {
        return rooms.value.firstOrNull { it.details.roomId == roomId }?.title.orEmpty()
            .ifBlank { getString(Res.string.room_empty_title) }
    }
}

/** Whether a call rings on this device, by its notification preferences and where the user is active. */
internal fun callsRingHere(
    notifications: Flow<NotificationPrefs>,
    activeHere: Flow<Boolean>,
    activeElsewhere: Flow<Boolean>,
): Flow<Boolean> = combine(notifications, activeHere, activeElsewhere) { notifications, here, elsewhere ->
    !notifications.doNotDisturb && when (notifications.ringHere) {
        RingHere.ALWAYS -> true
        RingHere.UNLESS_ACTIVE_ELSEWHERE -> here || !elsewhere
    }
}.distinctUntilChanged()
