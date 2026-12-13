package org.yapyap

import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.resolveDataDirectory
import org.yapyap.wiring.OrchestratorFactory

fun MainViewController() = ComposeUIViewController {
    val session = remember {
        val dataDir = resolveDataDirectory()
        val prefs = PrefsFile(dataDir)
        YapSession(
            orchestratorFactory = OrchestratorFactory(dataDir),
            dataDirectory = dataDir,
            notificationSink = platformNotificationSink(),
            readPrefs = prefs::read,
            writePrefs = prefs::write,
        ).also { it.start() }
    }
    App(session)
}
