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
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import org.yapyap.composeapp.R
import org.yapyap.gui.platform.ScreenCaptureRequests
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.AndroidNotifications

private const val NODE_CHANNEL = "node"

/** The service notification's own group: without one, a phone may stack it with a room's messages. */
private const val NODE_GROUP = "node"

/**
 * Keeps the process, and with it the node, alive in the background: a `specialUse` foreground service with a quiet
 * ongoing notification. In the always-on background mode [BackgroundRunner] starts it when the node is Running or
 * the app leaves the screen during a boot, and stops it when the node settles anywhere else; [BootReceiver] starts it
 * after a reboot or an update, and it then starts the session itself. In the periodic and push modes it runs only
 * through a call or a push wake until its messages are in ([BackgroundRunner.serviceWanted]), where the worker boots the node, and Android
 * does not start it again after the process dies. It never stops the node.
 *
 * While this device is in a call it is a `microphone` service too, which lets the call record with the screen off or
 * another app in front, and its notification names the call. Android grants that only while the app is on screen,
 * where calls are joined; a call whose microphone was refused is not given the type, and stays listening only. A shared
 * screen adds `mediaProjection` ([ScreenCaptureRequests]).
 */
class NodeService : Service() {
    private val app get() = application as YapYapApplication
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var following: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The foreground first: Android ends the app if a service started for it stops without. A start the runner no
        // longer wants (a call that ended before it ran), and a restart after the process died outside the always-on
        // mode, then find nothing to run for.
        val entered = enterForeground(app.calls.active.value, ScreenCaptureRequests.recording.value)
        if (!entered || !app.background.serviceWanted()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (following == null) {
            // From the current call on, so a change between the start above and here is not missed.
            following = scope.launch {
                combine(app.calls.active, ScreenCaptureRequests.recording, ::Pair)
                    .collect { (call, screen) -> enterForeground(call, screen) }
            }
        }
        if (!app.background.serviceSticky()) return START_NOT_STICKY
        if (app.session.orchestrator == null) app.session.start()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        ScreenCaptureRequests.serviceReady(false)
        super.onDestroy()
    }

    /**
     * False when Android refuses the foreground (`ForegroundServiceStartNotAllowedException`, which Android 12+ may
     * throw for a start from the background); the service then stops rather than run unprotected. A refused
     * microphone (no permission, or asked from the background) leaves the call to the special use alone.
     */
    private fun enterForeground(call: ActiveCall?, screen: Boolean): Boolean = try {
        if (call != null && mayRecord()) {
            try {
                startForeground(call, recording = true, screen)
            } catch (_: SecurityException) {
                startForeground(call, recording = false, screen)
            }
        } else {
            startForeground(call, recording = false, screen)
        }
        ScreenCaptureRequests.serviceReady(screen)
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun startForeground(call: ActiveCall?, recording: Boolean, screen: Boolean) {
        val microphone = if (recording) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val capture = microphone or if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> startForeground(
                AndroidNotifications.NODE_NOTIFICATION_ID,
                notification(call),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or capture,
            )

            // Before Android 14 a type is only asked for the microphone and the screen.
            else -> startForeground(AndroidNotifications.NODE_NOTIFICATION_ID, notification(call), capture)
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
        val alwaysOn = app.background.serviceSticky()
        val title = when {
            call != null -> R.string.node_call_title
            alwaysOn -> R.string.node_running_title
            else -> R.string.node_waking_title
        }
        val text = call?.roomTitle ?: if (alwaysOn) getString(R.string.node_running_text) else null
        val builder = NotificationCompat.Builder(this, NODE_CHANNEL)
            .setGroup(NODE_GROUP)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(title))
            .setContentText(text)
            .setCategory(if (call != null) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            // A push wake whose messages are in within Android's 10 seconds of delay shows nothing.
            .setForegroundServiceBehavior(
                if (call == null && !alwaysOn) NotificationCompat.FOREGROUND_SERVICE_DEFERRED
                else NotificationCompat.FOREGROUND_SERVICE_DEFAULT,
            )
        if (text == null) {
            builder.setCustomContentView(line(title, R.layout.notification_line_collapsed))
                .setCustomBigContentView(line(title, R.layout.notification_line))
        }
        return builder.build()
    }

    /**
     * A notification of only a title. Android 12 and later let every notification expand, unless its expanded view is no
     * higher than the collapsed one, as these two are at the usual text sizes.
     */
    private fun line(title: Int, layout: Int): RemoteViews =
        RemoteViews(packageName, layout).apply { setTextViewText(R.id.notification_line, getString(title)) }

    companion object {
        /**
         * Starts the service, or refreshes a running one. Android refuses a start from the background
         * (`ForegroundServiceStartNotAllowedException`) without the battery-optimization exemption or an exemption of
         * the moment, such as a high-priority FCM message's. [BackgroundRunner] starts it while the app is on screen
         * or just after it leaves, which Android still allows, and as a push arrives, for which the wake's worker is
         * enough if refused; the other starts that can land in the background (the
         * node coming up after a reboot, an update or a sticky restart) find the service already running, so a refusal
         * is dropped.
         */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, NodeService::class.java))
            } catch (_: IllegalStateException) {
                // Refused.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NodeService::class.java))
        }
    }
}
