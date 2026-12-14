package org.yapyap

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.yapyap.composeapp.R
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.session.ActiveCall

private const val NODE_CHANNEL = "node"
private const val NODE_NOTIFICATION_ID = 1

/**
 * Keeps the process, and with it the node, alive in the background: a `specialUse` foreground service with a quiet
 * ongoing notification. In the always-on background mode [BackgroundRunner] starts it when the node is Running or
 * the app leaves the screen during a boot, and stops it when the node settles anywhere else; [BootReceiver] starts it
 * after a reboot or an update, and it then starts the session itself. In the periodic mode it runs only through a
 * call. It never stops the node.
 *
 * While this device is in a call it is a `microphone` service too, which lets the call record with the screen off or
 * another app in front, and its notification names the call. Android grants that only while the app is on screen,
 * where calls are joined; a call whose microphone was refused is not given the type, and stays listening only.
 */
class NodeService : Service() {
    private val app get() = application as YapYapApplication
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var following: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val periodic = app.session.prefsController.prefs.value.notifications.background == BackgroundMode.PERIODIC
        // A restart after the process died finds the periodic mode with no call to hold.
        if (periodic && app.calls.active.value == null || !enterForeground(app.calls.active.value)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (following == null) {
            // From the current call on, so a change between the start above and here is not missed.
            following = scope.launch { app.calls.active.collect { call -> enterForeground(call) } }
        }
        if (app.session.orchestrator == null) app.session.start()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * False when Android refuses the foreground (`ForegroundServiceStartNotAllowedException`, which Android 12+ may
     * throw for a start from the background); the service then stops rather than run unprotected. A refused
     * microphone (no permission, or asked from the background) leaves the call to the special use alone.
     */
    private fun enterForeground(call: ActiveCall?): Boolean = try {
        if (call != null && mayRecord()) {
            try {
                startForeground(call, recording = true)
            } catch (_: SecurityException) {
                startForeground(call, recording = false)
            }
        } else {
            startForeground(call, recording = false)
        }
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun startForeground(call: ActiveCall?, recording: Boolean) {
        val microphone = if (recording) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> startForeground(
                NODE_NOTIFICATION_ID,
                notification(call),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or microphone,
            )

            // Before Android 14 a type is only asked for the microphone, which needs it from Android 11.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                startForeground(NODE_NOTIFICATION_ID, notification(call), microphone)

            else -> startForeground(NODE_NOTIFICATION_ID, notification(call))
        }
    }

    private fun mayRecord(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun notification(call: ActiveCall?): Notification {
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
            .setContentTitle(getString(if (call != null) R.string.node_call_title else R.string.node_running_title))
            .setContentText(call?.roomTitle ?: getString(R.string.node_running_text))
            .setCategory(if (call != null) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    companion object {
        /**
         * Starts the service, or refreshes a running one. Android 12+ refuses a start from the background without
         * the battery-optimization exemption. [BackgroundRunner] starts it while the app is on screen or just after
         * it leaves, which Android still allows; the other starts that can land in the background (the node coming up
         * after a reboot, an update or a sticky restart) find the service already running, so the refusal is
         * dropped.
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
