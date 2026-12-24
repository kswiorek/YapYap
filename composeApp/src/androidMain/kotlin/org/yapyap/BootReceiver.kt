package org.yapyap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.yapyap.gui.prefs.BackgroundMode

/**
 * Brings the node back after a reboot or an app update, which both end the process. In the always-on mode it starts
 * [NodeService], which starts the session; if the node then settles short of Running (no account yet), the service
 * stops again. In the periodic and push modes the broadcast's process start is enough: [BackgroundRunner] schedules
 * the sync runs again (WorkManager keeps them anyway), and push registrations outlive a reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val session = (context.applicationContext as YapYapApplication).session
                when (session.prefsController.prefs.value.notifications.background) {
                    BackgroundMode.ALWAYS_ON -> NodeService.start(context)
                    BackgroundMode.PERIODIC, BackgroundMode.PUSH -> Unit
                }
            }
        }
    }
}
