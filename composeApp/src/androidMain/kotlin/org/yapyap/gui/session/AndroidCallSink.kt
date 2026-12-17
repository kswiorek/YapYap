package org.yapyap.gui.session

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.CallDeclineReceiver
import org.yapyap.composeapp.R
import org.yapyap.protocol.RoomId

private const val CALLS_CHANNEL = "calls"
private const val CALL_NOTIFICATION_ID = 2

/**
 * Android's side of calls.
 *
 * - **Ringing:** a call-style notification on the calls channel, which rings with the ringtone until the call stops
 *   ringing. Answer opens the app and joins ([CallIntents.answer]); Decline declines without opening it
 *   ([CallDeclineReceiver]); tapping it opens the room, where the in-app dialog rings. It asks to show full screen,
 *   which a locked phone turns into the lock screen's call alert; answering unlocks first. Without the notification
 *   permission (Android 13+) nothing rings outside the app.
 * - **In a call:** the call audio mode (the phone's echo canceller and the earpiece need it) and audio focus, which
 *   pauses other apps' sound, and on the earpiece a proximity lock that turns the screen off at the ear. Before
 *   Android 12 the route is not observable, so the lock is held for the whole call. [active] lets the node service
 *   record in the background ([org.yapyap.NodeService]).
 */
class AndroidCallSink(context: Context) : CallSink {
    private val context: Context = context.applicationContext
    private val notifications = NotificationManagerCompat.from(this.context)
    private val audioManager: AudioManager = this.context.getSystemService(AudioManager::class.java)
    private val lock = Any()

    private val proximity: PowerManager.WakeLock? = this.context.getSystemService(PowerManager::class.java)
        .takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
        ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "YapYap:call")
        ?.apply { setReferenceCounted(false) }

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()

    /** Built on Android 12+ only: its type does not exist before. */
    private val routeListener by lazy {
        AudioManager.OnCommunicationDeviceChangedListener { device -> followRoute(device) }
    }

    private val _active = MutableStateFlow<ActiveCall?>(null)

    /** The call this device is in, as [inCall] last said. */
    val active: StateFlow<ActiveCall?> = _active.asStateFlow()

    init {
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(CALLS_CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(this.context.getString(R.string.channel_calls))
                .setDescription(this.context.getString(R.string.channel_calls_desc))
                .setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setVibrationEnabled(true)
                .build(),
        )
    }

    @SuppressLint("MissingPermission") // Checked by mayPostNotifications.
    override fun ring(call: RingingCall?) {
        if (call == null) {
            notifications.cancel(CALL_NOTIFICATION_ID)
            return
        }
        if (!context.mayPostNotifications()) return
        val caller = Person.Builder().setName(call.caller).build()
        val open = RoomIntents.openIntent(context, call.roomId)
        val notification = NotificationCompat.Builder(context, CALLS_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.call_ringing_title, call.caller))
            .setContentText(context.getString(R.string.call_ringing_text, call.roomTitle))
            .setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    caller,
                    CallIntents.declineIntent(context, call.roomId),
                    CallIntents.answerIntent(context, call.roomId),
                ),
            )
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .build()
        // Insistent: the ringtone repeats until the notification goes.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        notifications.notify(CALL_NOTIFICATION_ID, notification)
    }

    override fun inCall(call: ActiveCall?) {
        synchronized(lock) {
            val was = _active.value
            _active.value = call
            if (was == null && call != null) enterCall()
            if (was != null && call == null) leaveCall()
        }
    }

    private fun enterCall() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.requestAudioFocus(focus)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, routeListener)
            followRoute(audioManager.communicationDevice)
        } else {
            holdProximity(true)
        }
    }

    private fun leaveCall() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.removeOnCommunicationDeviceChangedListener(routeListener)
        }
        holdProximity(false)
        audioManager.abandonAudioFocusRequest(focus)
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun followRoute(device: AudioDeviceInfo?) {
        synchronized(lock) {
            if (_active.value != null) holdProximity(device?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        }
    }

    /** A call has no end time to give the lock; leaving the call releases it, once the ear has moved away. */
    @SuppressLint("WakelockTimeout")
    private fun holdProximity(hold: Boolean) {
        val proximity = proximity ?: return
        if (hold && !proximity.isHeld) proximity.acquire()
        if (!hold && proximity.isHeld) proximity.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }

    /** Takes the ringing notification away at once, before the call stops ringing. */
    fun stopRinging() {
        notifications.cancel(CALL_NOTIFICATION_ID)
    }
}

/** The intents of a ringing call's notification buttons, and their reading back by the app and [CallDeclineReceiver]. */
object CallIntents {
    private const val ACTION_ANSWER_CALL = "org.yapyap.action.ANSWER_CALL"
    private const val ACTION_DECLINE_CALL = "org.yapyap.action.DECLINE_CALL"

    internal fun answerIntent(context: Context, roomId: RoomId): PendingIntent =
        RoomIntents.launcherIntent(context, ACTION_ANSWER_CALL, roomId)

    internal fun declineIntent(context: Context, roomId: RoomId): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(ACTION_DECLINE_CALL, RoomIntents.roomUri(roomId)).setClass(context, CallDeclineReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Joins the call a ringing notification's Answer names; any other intent, or one replayed from recents, is ignored. */
    fun answer(session: YapSession, intent: Intent) {
        RoomIntents.roomFrom(intent, ACTION_ANSWER_CALL)?.let(session::answerCall)
    }

    /** Declines the call a ringing notification's Decline names. */
    fun decline(session: YapSession, intent: Intent) {
        RoomIntents.roomFrom(intent, ACTION_DECLINE_CALL)?.let(session::declineCall)
    }
}
