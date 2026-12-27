package org.yapyap.gui.platform

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.composeapp.R
import kotlin.math.roundToInt

/**
 * Android's picture-in-picture window, which MainActivity turns into by itself when the user goes to another app while a
 * picture is offered. The system draws its close and expand buttons; ours beside them are mute and leave. A device
 * without the feature, or a user who turned it off for the app, just leaves the app. Main thread only.
 */
object ActivityPictureInPicture : PictureInPicture {
    private const val ACTION_MUTE = "org.yapyap.action.PICTURE_MUTE"
    private const val ACTION_LEAVE = "org.yapyap.action.PICTURE_LEAVE"

    /** The shapes the system takes, 1:2.39 to 2.39:1; anything beyond them it refuses with an exception. */
    private val SHAPES = 0.42f..2.38f
    private const val SHAPE_UNITS = 1000

    private var activity: ComponentActivity? = null
    private var offered: OfferedPicture? = null

    private val activeMutable = MutableStateFlow(false)
    override val active: StateFlow<Boolean> = activeMutable.asStateFlow()

    /** Call it for each new instance of the activity, in `onCreate`. */
    fun register(activity: ComponentActivity) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        this.activity = activity
        activeMutable.value = activity.isInPictureInPictureMode
        activity.addOnPictureInPictureModeChangedListener { changed ->
            activeMutable.value = changed.isInPictureInPictureMode
            if (changed.isInPictureInPictureMode) return@addOnPictureInPictureModeChangedListener
            // Closed, the activity has stopped by now; expanded, it is on screen.
            val expanded = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            offered?.let { if (expanded) it.onExpand() else it.onClose() }
        }
        val buttons = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_MUTE -> offered?.onMute()
                    ACTION_LEAVE -> offered?.onLeave()
                }
            }
        }
        val filter = IntentFilter(ACTION_MUTE).apply { addAction(ACTION_LEAVE) }
        ContextCompat.registerReceiver(activity, buttons, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                activity.unregisterReceiver(buttons)
                if (ActivityPictureInPicture.activity !== activity) return
                ActivityPictureInPicture.activity = null
                activeMutable.value = false
            }
        })
    }

    override fun offer(picture: OfferedPicture?) {
        offered = picture
        val activity = activity ?: return
        val params = PictureInPictureParams.Builder().setAutoEnterEnabled(picture != null)
        if (picture != null) {
            val shape = (picture.shape.coerceIn(SHAPES) * SHAPE_UNITS).roundToInt()
            params.setAspectRatio(Rational(shape, SHAPE_UNITS)).setActions(
                listOf(
                    if (picture.muted) {
                        activity.button(ACTION_MUTE, R.drawable.ic_call_mic_off, R.string.call_unmute)
                    } else {
                        activity.button(ACTION_MUTE, R.drawable.ic_call_mic, R.string.call_mute)
                    },
                    activity.button(ACTION_LEAVE, R.drawable.ic_call_leave, R.string.call_leave),
                ),
            )
        }
        activity.setPictureInPictureParams(params.build())
        // The system has no call that closes the window: the app goes to the back as if its user had closed it.
        if (picture == null && activity.isInPictureInPictureMode) activity.moveTaskToBack(false)
    }

    private fun Context.button(action: String, @DrawableRes icon: Int, @StringRes label: Int): RemoteAction {
        val intent = Intent(action).setPackage(packageName)
        val text = getString(label)
        return RemoteAction(
            Icon.createWithResource(this, icon),
            text,
            text,
            PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_IMMUTABLE),
        )
    }
}
