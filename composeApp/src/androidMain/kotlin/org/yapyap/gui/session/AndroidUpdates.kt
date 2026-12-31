package org.yapyap.gui.session

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.yapyap.composeapp.R
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.ReleaseAsset
import org.yapyap.orchestrator.OrchestratorState

private const val UPDATES_CHANNEL = "updates"
private const val PREFS = "updates"
private const val NOTIFIED_VERSION = "notifiedVersion"

/** A build that cannot install its own updates (a debug build): the user gets the APK from the release's page. */
object ReleasePageUpdater : AppUpdater {
    override val method = UpdateMethod.RELEASE_PAGE
    override suspend fun installedOverRunning(): String? = null
    override fun restart() = Unit
    override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit) = false
}

/**
 * Posts one notification per new version while the node runs, with or without a screen; tapping it opens the app, whose
 * notice installs it, or else the release's page. Which version it told about is kept, so a restart does not repeat it.
 */
class AndroidUpdateNotifier(private val context: Context, private val session: YapSession) {
    private val told = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun start() {
        createUpdatesChannel(context)
        session.scope.launch {
            session.orchestratorFlow.filterNotNull().collectLatest { orchestrator ->
                orchestrator.state.collectLatest { state ->
                    if (state != OrchestratorState.Running) return@collectLatest
                    val runtime = runGuarded { orchestrator.runtime() }.getOrNull() ?: return@collectLatest
                    runtime.updates.filterNotNull().collect(::notify)
                }
            }
        }
    }

    private fun notify(update: AvailableUpdate) {
        if (told.getString(NOTIFIED_VERSION, null) == update.version || !context.mayPostNotifications()) return
        val installs = session.updater.method == UpdateMethod.INSTALLER
        val open = if (installs) {
            AndroidNotifications.appLaunchIntent(context)
        } else {
            PendingIntent.getActivity(
                context,
                0,
                Intent(Intent.ACTION_VIEW, Uri.parse(update.releaseUrl)),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        postUpdateNotification(
            context,
            title = context.getString(R.string.update_title, update.version),
            text = context.getString(if (installs) R.string.update_text_install else R.string.update_text),
            open,
        )
        told.edit().putString(NOTIFIED_VERSION, update.version).apply()
    }
}

/** Tells that YapYap was updated: the system ended it for that and does not open it again by itself. */
fun notifyUpdated(context: Context) {
    if (!context.mayPostNotifications()) return
    createUpdatesChannel(context)
    postUpdateNotification(
        context,
        title = context.getString(R.string.updated_title),
        text = context.getString(R.string.updated_text),
        AndroidNotifications.appLaunchIntent(context),
    )
}

private fun createUpdatesChannel(context: Context) = AndroidNotifications.createChannel(
    context,
    UPDATES_CHANNEL,
    NotificationManagerCompat.IMPORTANCE_LOW,
    R.string.channel_updates,
    R.string.channel_updates_desc,
)

private fun postUpdateNotification(context: Context, title: String, text: String, open: PendingIntent) {
    val notification = NotificationCompat.Builder(context, UPDATES_CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setAutoCancel(true)
        .setContentIntent(open)
        .build()
    NotificationManagerCompat.from(context).notify(AndroidNotifications.UPDATE_NOTIFICATION_ID, notification)
}
