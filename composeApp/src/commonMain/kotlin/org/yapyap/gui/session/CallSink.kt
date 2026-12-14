package org.yapyap.gui.session

import org.yapyap.protocol.RoomId

/** A call ringing on this device, as the platform shows it outside the window. */
data class RingingCall(val roomId: RoomId, val roomTitle: String, val caller: String)

/** The call this device is in. */
data class ActiveCall(val roomId: RoomId, val roomTitle: String)

/**
 * The platform's side of calls beyond the window: ringing while the app is not on screen, and the device's audio while
 * in a call (on Android the call audio mode, audio focus, the proximity sensor and a foreground service that may
 * record). [org.yapyap.gui.state.CallNotifier] feeds it while the node runs and clears both when it stops.
 */
interface CallSink {
    /** Rings for [call], one at a time like the in-app dialog; null stops ringing. */
    fun ring(call: RingingCall?)

    /** This device is in [call]; null when it is in none. */
    fun inCall(call: ActiveCall?)

    object NoOp : CallSink {
        override fun ring(call: RingingCall?) = Unit

        override fun inCall(call: ActiveCall?) = Unit
    }
}
