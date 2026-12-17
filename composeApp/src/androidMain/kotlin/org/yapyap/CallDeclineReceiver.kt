package org.yapyap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.yapyap.gui.session.CallIntents

/** A ringing call's Decline, from its notification: declines without opening the app, and stops the ringing at once. */
class CallDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as YapYapApplication
        app.calls.stopRinging()
        CallIntents.decline(app.session, intent)
    }
}
