package org.yapyap.gui.session

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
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

/**
 * Android's side of calls outside the audio system: a call-style notification on the calls channel, which rings with
 * the ringtone until the call stops ringing, and the active call state for [org.yapyap.NodeService]'s microphone
 * service type and the periodic mode's call wake. [org.yapyap.BackgroundRunner] keeps the node while a call rings
 * here ([ringing]). Answer opens the app and joins ([CallIntents.answer]); Decline
 * declines without opening it ([CallDeclineReceiver]); tapping it opens the room, where the in-app dialog rings. It
 * asks to show full screen, which a locked phone turns into the lock screen's call alert; answering unlocks first.
 * Without the notification permission (Android 13+) nothing rings outside the app. The call's audio mode, focus,
 * routing and proximity lock belong to [org.yapyap.media.AndroidMediaNative].
 */
class AndroidCallSink(context: Context) : CallSink {
    private val context: Context = context.applicationContext
    private val notifications = NotificationManagerCompat.from(this.context)

    private val _active = MutableStateFlow<ActiveCall?>(null)

    /** The call this device is in, as [inCall] last said. */
    val active: StateFlow<ActiveCall?> = _active.asStateFlow()

    private val _ringing = MutableStateFlow<RingingCall?>(null)

    /** The call ringing outside the app, until it is answered, declined or stops ringing; null while none does. */
    val ringing: StateFlow<RingingCall?> = _ringing.asStateFlow()

    init {
        AndroidTelecom.init(this.context)
        AndroidNotifications.createChannel(
            this.context,
            CALLS_CHANNEL,
            NotificationManagerCompat.IMPORTANCE_HIGH,
            R.string.channel_calls,
            R.string.channel_calls_desc,
        ) {
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            setVibrationEnabled(true)
        }
    }

    /** By the calls channel's sound. */
    override val ringsAloud: Boolean = true

    @SuppressLint("MissingPermission") // Checked by mayPostNotifications.
    override suspend fun ring(call: RingingCall?) {
        if (call == null) {
            notifications.cancel(AndroidNotifications.CALL_NOTIFICATION_ID)
            AndroidTelecom.ring(null)
            _ringing.value = null
            return
        }
        // Without the permission nothing rings outside the app, and nothing waits for the user.
        if (!context.mayPostNotifications()) return
        _ringing.value = call
        AndroidTelecom.ring(call)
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
        notifications.notify(AndroidNotifications.CALL_NOTIFICATION_ID, notification)
    }

    override fun inCall(call: ActiveCall?) {
        _active.value = call
        AndroidTelecom.inCall(call)
    }

    /** Takes the ringing notification away at once, before the call stops ringing. */
    fun stopRinging() {
        notifications.cancel(AndroidNotifications.CALL_NOTIFICATION_ID)
        AndroidTelecom.ring(null)
        _ringing.value = null
    }
}

/** The intents of a ringing call's notification buttons, and their reading back by the app and [CallDeclineReceiver]. */
object CallIntents {
    private const val ACTION_ANSWER_CALL = "org.yapyap.action.ANSWER_CALL"
    private const val ACTION_DECLINE_CALL = "org.yapyap.action.DECLINE_CALL"

    internal fun answerIntent(context: Context, roomId: RoomId): PendingIntent =
        AndroidNotifications.launcherIntent(context, ACTION_ANSWER_CALL, roomId)

    internal fun declineIntent(context: Context, roomId: RoomId): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(ACTION_DECLINE_CALL, AndroidNotifications.roomUri(roomId)).setClass(context, CallDeclineReceiver::class.java),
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
