package org.yapyap

import android.app.Application
import android.content.Context
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.io.files.Path
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.platform.ScreenCaptureRequests
import org.yapyap.gui.session.AndroidCallRinger
import org.yapyap.gui.session.AndroidCallSink
import org.yapyap.gui.session.AndroidTelecom
import org.yapyap.gui.session.AndroidUpdateNotifier
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.resolveDataDirectory
import org.yapyap.wiring.OrchestratorFactory

/**
 * Owns the process's one [YapSession]: activities come and go (rotation, back, the task swiped away) and only render
 * it, so none of them restarts the core. The session starts when the activity's GUI, [NodeService] or a background
 * worker first asks; [BackgroundRunner] keeps the node running in the background as the user's mode says, through a
 * push wake and through a call ([AndroidCallSink] holds the call's ringing and Telecom state; the audio owner is
 * AndroidMediaNative). [AndroidPushManager] keeps this device's push target in step while the node runs, in the push
 * mode, and withdraws it in the others.
 *
 * Each of `:androidApp`'s flavors subclasses it with its push transports ([createFcmBridge]) and its way to update
 * ([createUpdater]); the manifest names that subclass.
 */
abstract class YapYapApplication : Application() {
    lateinit var session: YapSession
        private set

    lateinit var background: BackgroundRunner
        private set

    lateinit var calls: AndroidCallSink
        private set

    lateinit var push: AndroidPushManager
        private set

    /** FCM through Google Play services: the play flavor's, or null in the foss flavor, which has none. */
    protected abstract fun createFcmBridge(): FcmBridge?

    /** The flavor's name in the released APKs' file names, `play` or `foss`: updates stay with it. */
    protected abstract val releaseFlavor: String

    /** Installs updates itself in the APKs of a GitHub release; a build that a store updates has no code for it. */
    protected abstract fun createUpdater(): AppUpdater

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        val dataDir = resolveDataDirectory()
        val prefs = PrefsFile(dataDir)
        calls = AndroidCallSink(this)
        session = YapSession(
            orchestratorFactory = OrchestratorFactory(
                this,
                dataDir,
                callRouter = AndroidTelecom,
                screenAccess = ScreenCaptureRequests,
                releaseFlavor = releaseFlavor,
            ),
            dataDirectory = dataDir,
            notificationSink = platformNotificationSink(),
            callSink = calls,
            callRinger = AndroidCallRinger(this),
            updater = createUpdater(),
            readPrefs = prefs::read,
            writePrefs = prefs::write,
        )
        // Nothing is on screen until an activity resumes, so notifications show until then.
        session.setWindowFocused(false)
        push = AndroidPushManager(
            scope = session.scope,
            fcm = createFcmBridge(),
            unifiedPush = ConnectorUnifiedPushBridge(this),
            store = PushRegistrationFile(Path(noBackupFilesDir.absolutePath)),
            prefs = session.prefsController.prefs.map { it.activePush() }.distinctUntilChanged(),
        )
        // Before onCreate returns: an FCM push that started this process is delivered right after it.
        push.initOnColdStart()
        push.start(session.orchestratorFlow)
        background = BackgroundRunner(
            scope = session.scope,
            prefs = session.prefsController.prefs,
            windowFocused = session.windowFocused,
            calls = calls.active,
            ringing = calls.ringing,
            node = SessionBackgroundNode(session),
            platform = AndroidBackgroundPlatform(this, beforeEnd = session.prefsController::flush),
            restartPending = { push.restartPending },
        )
        background.start()
        AndroidUpdateNotifier(this, session).start()
    }

    companion object {
        var appContext: Context? = null
            private set
    }
}
