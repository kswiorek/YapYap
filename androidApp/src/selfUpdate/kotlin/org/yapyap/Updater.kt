package org.yapyap

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.composeapp.R
import org.yapyap.config.ReleaseAsset
import org.yapyap.gui.platform.InstallConfirmation
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.UpdateMethod
import org.yapyap.gui.session.downloadRelease
import org.yapyap.gui.session.notifyUpdated
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** How long an answer may take once the system's question is gone; Android 12 gives none when the user taps beside it. */
private val ANSWER_TIMEOUT = 10.seconds

internal fun appUpdater(app: YapYapApplication): AppUpdater = SelfUpdater(app)

/**
 * Installs a release's APK over the running app (docs/modules/updates.md §4.5). Android takes only one signed with the
 * app's own key, asks the user unless it allows the app to update itself silently, and ends the process to replace it.
 */
private class SelfUpdater(private val app: YapYapApplication) : AppUpdater {
    override val method = UpdateMethod.INSTALLER
    override suspend fun installedOverRunning(): String? = null
    override fun restart() = Unit

    override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit): Boolean {
        if (!mayInstall()) return false
        val installer = app.packageManager.packageInstaller
        // What a refusal, or a process that ended in the middle of a download, left behind.
        installer.mySessions.forEach { left -> runCatching { installer.abandonSession(left.sessionId) } }
        val params = SessionParams(SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            return installer.openSession(id).use { session ->
                runInterruptible(Dispatchers.IO) {
                    session.openWrite("YapYap.apk", 0, -1).use { output ->
                        downloadRelease(asset, output, onProgress)
                        session.fsync(output)
                    }
                }
                commit(session, id)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    /** Whether the user lets YapYap install apps, on the system's page for it if they have not yet. */
    private suspend fun mayInstall(): Boolean {
        val packages = app.packageManager
        if (packages.canRequestPackageInstalls()) return true
        withContext(Dispatchers.Main) { Toast.makeText(app, R.string.update_allow, Toast.LENGTH_LONG).show() }
        InstallConfirmation.show(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", app.packageName, null)),
        )
        return packages.canRequestPackageInstalls()
    }

    /** Whether the system installed it, which mostly ends the process first; false when the user refused. */
    private suspend fun commit(session: PackageInstaller.Session, id: Int): Boolean {
        val answers = Channel<Intent>(Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                answers.trySend(intent)
            }
        }
        val action = "${app.packageName}.UPDATE_STATUS"
        ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            // Mutable: the installer adds its answer to the intent.
            val address = PendingIntent.getBroadcast(
                app, id, Intent(action).setPackage(app.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(address.intentSender)
            var answer = answers.receive()
            if (answer.status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                val question = checkNotNull(IntentCompat.getParcelableExtra(answer, Intent.EXTRA_INTENT, Intent::class.java)) {
                    "The installer asks nothing"
                }
                // Android shows no screen of an app that is not on screen itself.
                app.session.windowFocused.first { it }
                InstallConfirmation.show(question)
                answer = withTimeoutOrNull(ANSWER_TIMEOUT) { answers.receive() } ?: return false
            }
            return when (answer.status) {
                PackageInstaller.STATUS_SUCCESS -> true
                PackageInstaller.STATUS_FAILURE_ABORTED -> false
                else -> throw IOException(
                    answer.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "The system refused the update",
                )
            }
        } finally {
            app.unregisterReceiver(receiver)
        }
    }

    private val Intent.status: Int get() = getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
}

/** Runs in the new version once Android has replaced the app, which it does not open again. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) notifyUpdated(context)
    }
}
