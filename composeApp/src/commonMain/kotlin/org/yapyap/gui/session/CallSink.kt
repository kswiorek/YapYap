package org.yapyap.gui.session

import org.yapyap.protocol.RoomId

/** A call ringing on this device, as the platform shows it outside the window. */
data class RingingCall(val roomId: RoomId, val roomTitle: String, val caller: String)

/** The call this device is in. */
data class ActiveCall(val roomId: RoomId, val roomTitle: String)

/**
 * The platform's side of calls beyond the window: ringing while the app is not on screen, and the active call state (a
 * desktop's notification; on Android the ringing notification, Telecom account and the node service's microphone type;
 * call audio mode, focus, routing and the proximity lock live in the platform's media stack).
 * [org.yapyap.gui.state.CallNotifier] feeds it while the node runs and clears both when it stops.
 */
interface CallSink {
    /** Whether [ring] sounds the ringtone itself; otherwise the app's [CallRinger] goes on ringing beside it. */
    val ringsAloud: Boolean

    /** Rings for [call], one at a time like the in-app dialog; null stops ringing. */
    suspend fun ring(call: RingingCall?)

    /** This device is in [call]; null when it is in none. */
    fun inCall(call: ActiveCall?)

    object NoOp : CallSink {
        override val ringsAloud: Boolean = false

        override suspend fun ring(call: RingingCall?) = Unit

        override fun inCall(call: ActiveCall?) = Unit
    }
}
