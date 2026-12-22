package org.yapyap

import android.app.Application
import android.content.Context
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.session.AndroidCallSink
import org.yapyap.gui.session.AndroidUpdateNotifier
import org.yapyap.gui.session.AndroidUpdater
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.resolveDataDirectory
import org.yapyap.wiring.OrchestratorFactory

/**
 * Owns the process's one [YapSession]: activities come and go (rotation, back, the task swiped away) and only render
 * it, so none of them restarts the core. The session starts when the activity's GUI, [NodeService] or a background
 * worker first asks; [BackgroundRunner] keeps the node running in the background as the user's mode says, and through
 * a call ([AndroidCallSink] holds the call's ringing and Telecom state; the audio owner is AndroidMediaNative).
 */
class YapYapApplication : Application() {
    lateinit var session: YapSession
        private set

    lateinit var background: BackgroundRunner
        private set

    lateinit var calls: AndroidCallSink
        private set

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        val dataDir = resolveDataDirectory()
        val prefs = PrefsFile(dataDir)
        calls = AndroidCallSink(this)
        session = YapSession(
            orchestratorFactory = OrchestratorFactory(this, dataDir),
            dataDirectory = dataDir,
            notificationSink = platformNotificationSink(),
            callSink = calls,
            updater = AndroidUpdater,
            readPrefs = prefs::read,
            writePrefs = prefs::write,
        )
        // Nothing is on screen until an activity resumes, so notifications show until then.
        session.setWindowFocused(false)
        background = BackgroundRunner(this, session, calls.active)
        background.start()
        AndroidUpdateNotifier(this, session).start()
    }

    companion object {
        var appContext: Context? = null
            private set
    }
}
