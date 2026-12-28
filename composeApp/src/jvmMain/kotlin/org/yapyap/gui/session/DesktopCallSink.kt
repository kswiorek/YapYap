package org.yapyap.gui.session

import org.jetbrains.compose.resources.getString
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_incoming_from

/**
 * A desktop's side of calls beyond the window: a notification for one ringing while [allowed] says notifications may be
 * raised. It is silent, since [CallRinger] makes the sound.
 */
class DesktopCallSink(private val notifications: NotificationSink, private val allowed: () -> Boolean) : CallSink {
    override val ringsAloud: Boolean = false

    private var shown: RoomId? = null

    override suspend fun ring(call: RingingCall?) {
        shown?.let { notifications.clear(NotificationKind.CALL, it) }
        shown = null
        if (call == null || !allowed()) return
        val title = getString(Res.string.call_incoming_from, call.caller)
        notifications.notify(NotificationKind.CALL, call.roomId, NotificationContent(title, call.roomTitle, silent = true))
        shown = call.roomId
    }

    override fun inCall(call: ActiveCall?) = Unit
}
