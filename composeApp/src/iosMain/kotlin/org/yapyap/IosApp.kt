package org.yapyap

import org.yapyap.gui.platform.PickedFiles
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.session.BundledCallRinger
import org.yapyap.gui.session.IosCallSink
import org.yapyap.gui.session.IosNotifications
import org.yapyap.gui.session.IosShares
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.playSound
import org.yapyap.gui.session.resolveDataDirectory
import org.yapyap.wiring.OrchestratorFactory

/**
 * Owns the process's one [YapSession], which the view controller only renders. The Swift app calls [launch] while it
 * launches, on the main thread: iOS takes the background refresh's handler and the notifications' delegate only then.
 */
object IosApp {
    private val callSink = IosCallSink()

    val session: YapSession by lazy {
        val dataDir = resolveDataDirectory()
        val prefs = PrefsFile(dataDir)
        YapSession(
            orchestratorFactory = OrchestratorFactory(dataDir),
            dataDirectory = dataDir,
            notificationSink = platformNotificationSink(),
            callSink = callSink,
            callRinger = BundledCallRinger(::playSound),
            readPrefs = prefs::read,
            writePrefs = prefs::write,
        ).also {
            // Nothing is on screen until the app becomes active, so notifications show until then.
            it.setWindowFocused(false)
        }
    }

    private val lifecycle by lazy { IosNodeLifecycle(session, callSink.active) }

    fun launch() {
        PickedFiles.deleteLeftovers()
        IosNotifications.listen(session)
        lifecycle.start()
    }

    fun receiveShares() = IosShares.receive(session)
}
