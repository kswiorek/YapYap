package org.yapyap

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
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
import org.yapyap.gui.session.AndroidNotifications

private const val NODE_CHANNEL = "node"

/**
 * Keeps the process, and with it the node, alive in the background: a `specialUse` foreground service with a quiet
 * ongoing notification. In the always-on background mode [BackgroundRunner] starts it when the node is Running or
 * the app leaves the screen during a boot, and stops it when the node settles anywhere else; [BootReceiver] starts it
 * after a reboot or an update, and it then starts the session itself. In the periodic and push modes it runs only
 * through a call or a push wake's window ([BackgroundRunner.serviceWanted]), and Android does not start it again
 * after the process dies. It never stops the node.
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
        // A start the runner no longer wants (a wake window that ended, a call that ended before it ran), and a
        // restart after the process died outside the always-on mode, find nothing to run for.
        if (!app.background.serviceWanted() || !enterForeground(app.calls.active.value)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (following == null) {
            // From the current call on, so a change between the start above and here is not missed.
            following = scope.launch { app.calls.active.collect { call -> enterForeground(call) } }
        }
        if (app.session.orchestrator == null) app.session.start()
        return if (app.background.serviceSticky()) START_STICKY else START_NOT_STICKY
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
                AndroidNotifications.NODE_NOTIFICATION_ID,
                notification(call),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or microphone,
            )

            // Before Android 14 a type is only asked for the microphone, which needs it from Android 11.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                startForeground(AndroidNotifications.NODE_NOTIFICATION_ID, notification(call), microphone)

            else -> startForeground(AndroidNotifications.NODE_NOTIFICATION_ID, notification(call))
        }
    }

    private fun mayRecord(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun notification(call: ActiveCall?): Notification {
        AndroidNotifications.createChannel(
            this,
            NODE_CHANNEL,
            NotificationManagerCompat.IMPORTANCE_LOW,
            R.string.channel_node,
            R.string.channel_node_desc,
        ) {
            setShowBadge(false)
        }
        val open = AndroidNotifications.appLaunchIntent(this)
        val alwaysOn = app.session.prefsController.prefs.value.notifications.background == BackgroundMode.ALWAYS_ON
        val title = when {
            call != null -> R.string.node_call_title
            alwaysOn -> R.string.node_running_title
            else -> R.string.node_wake_title
        }
        val text = call?.roomTitle ?: getString(if (alwaysOn) R.string.node_running_text else R.string.node_wake_text)
        return NotificationCompat.Builder(this, NODE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(title))
            .setContentText(text)
            .setCategory(if (call != null) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    companion object {
        /**
         * Starts the service, or refreshes a running one; false when Android refused it. Android 12+ refuses a start
         * from the background (`ForegroundServiceStartNotAllowedException`) without the battery-optimization
         * exemption or an exemption of the moment, such as a high-priority FCM message's. [BackgroundRunner] starts it
         * while the app is on screen or just after it leaves, which Android still allows, and for a push wake, which
         * falls back to a worker when refused; the other starts that can land in the background (the node coming up
         * after a reboot, an update or a sticky restart) find the service already running, so their refusal is
         * dropped.
         */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, NodeService::class.java))
            true
        } catch (_: IllegalStateException) {
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NodeService::class.java))
        }
    }
}
