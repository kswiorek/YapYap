package org.yapyap

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import kotlinx.io.files.Path
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.resolveDataDirectory

class MainActivity : ComponentActivity() {
    private var session: YapSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val dataDir: Path = resolveDataDirectory()
        val prefs = PrefsFile(dataDir)
        session = YapSession(
            dataDirectory = dataDir,
            notificationSink = platformNotificationSink(),
            readPrefs = prefs::read,
            writePrefs = prefs::write,
        ).also { it.start() }
        setContent {
            App(session)
        }
    }

    override fun onDestroy() {
        session?.stop()
        super.onDestroy()
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    App(null)
}
