package org.yapyap

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.yapyap.composeapp.R

private const val NODE_CHANNEL = "node"
private const val NODE_NOTIFICATION_ID = 1

/**
 * Keeps the process, and with it the node, alive in the background: a `specialUse` foreground service with a quiet
 * ongoing notification, for the always-on background mode. [BackgroundRunner] starts it while the node is Running and
 * stops it when the node settles anywhere else; [BootReceiver] starts it after a reboot or an update, and it then
 * starts the session itself. It never stops the node.
 */
class NodeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!enterForeground()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val session = (application as YapYapApplication).session
        if (session.orchestrator == null) session.start()
        return START_STICKY
    }

    /**
     * False when Android refuses the foreground (`ForegroundServiceStartNotAllowedException`, which Android 12+ may
     * throw for a start from the background); the service then stops rather than run unprotected.
     */
    private fun enterForeground(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NODE_NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NODE_NOTIFICATION_ID, notification())
        }
        true
    } catch (_: IllegalStateException) {
        false
    }

    private fun notification(): Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(NODE_CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.channel_node))
                .setDescription(getString(R.string.channel_node_desc))
                .setShowBadge(false)
                .build(),
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, NODE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.node_running_title))
            .setContentText(getString(R.string.node_running_text))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    companion object {
        /**
         * Starts the service, or refreshes a running one. Android 12+ refuses a start from the background without
         * the battery-optimization exemption; the starts that can land there (the node reaching Running after a boot
         * or a sticky restart) find the service already running, so the refusal is dropped.
         */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, NodeService::class.java))
            } catch (_: IllegalStateException) {
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NodeService::class.java))
        }
    }
}
