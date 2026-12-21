package org.yapyap

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.yapyap.gui.platform.DocumentRequests
import org.yapyap.gui.platform.PermissionRequests
import org.yapyap.gui.platform.QrScanRequests
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.session.CallIntents
import org.yapyap.gui.session.RoomIntents
import org.yapyap.gui.session.ShareIntents
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.resolveDarkTheme

private const val BACKGROUND_PREFS = "background"
private const val BATTERY_EXEMPTION_ASKED = "batteryExemptionAsked"

/**
 * Renders the application's [YapSession]; the session, and the node in it, outlive this activity. One instance, in
 * the app's own task (`singleTask`): a share from another app, a tapped notification or a call's Answer comes to it
 * through [onNewIntent].
 */
class MainActivity : ComponentActivity() {
    private val session: YapSession get() = (application as YapYapApplication).session
    private val permissionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Transparent system bars let the app background (drawn edge to edge) show behind them. A non-auto style is
        // what turns off Android's contrast scrim behind the 3-button navigation bar — an auto style keeps it, painting
        // black or white behind the buttons. The icon appearance follows the app's theme in applySystemBars().
        val transparentSystemBars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = transparentSystemBars, navigationBarStyle = transparentSystemBars)
        super.onCreate(savedInstanceState)
        DocumentRequests.register(this) { ShareIntents.offer(session, it) }
        PermissionRequests.register(this)
        QrScanRequests.register(this)
        if (savedInstanceState == null) {
            RoomIntents.open(session, intent)
            CallIntents.answer(session, intent)
            ShareIntents.receive(session, intent)
            askBackgroundPermissions()
        }
        setContent {
            val prefs by session.prefsController.prefs.collectAsState()
            val dark = resolveDarkTheme(prefs.appearance.theme)
            SideEffect { applySystemBars(dark) }
            App(session)
        }
    }

    /**
     * Keeps the system bar icons readable against the app's own background (light icons on the dark palette, dark
     * icons on the light one). The bars stay visible and transparent over the edge-to-edge app background.
     */
    private fun applySystemBars(darkTheme: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
    }

    override fun onDestroy() {
        permissionScope.cancel()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        RoomIntents.open(session, intent)
        CallIntents.answer(session, intent)
        ShareIntents.receive(session, intent)
    }

    override fun onResume() {
        super.onResume()
        session.setWindowFocused(true)
    }

    override fun onPause() {
        session.setWindowFocused(false)
        super.onPause()
    }

    /** Message notifications need the permission from Android 13; the battery exemption is asked after it. */
    private fun askBackgroundPermissions() {
        permissionScope.launch {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !PermissionRequests.granted(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                PermissionRequests.request(listOf(Manifest.permission.POST_NOTIFICATIONS))
            }
            askBatteryExemption()
        }
    }

    /**
     * The exemption keeps app standby and vendors' battery managers from restricting the always-on mode's node
     * service, and lets the app start it from the background (Android 12+); the periodic mode needs none, and the push
     * mode falls back to a worker where a wake can't start it (its push rows in Settings offer the exemption). Asked
     * once: after a refusal it stays in the system's battery settings. The request is fine outside Google Play, where
     * this app is not distributed.
     */
    @SuppressLint("BatteryLife")
    private fun askBatteryExemption() {
        val prefs = getSharedPreferences(BACKGROUND_PREFS, MODE_PRIVATE)
        val power = getSystemService(PowerManager::class.java)
        val alwaysOn = session.prefsController.prefs.value.notifications.background == BackgroundMode.ALWAYS_ON
        if (!alwaysOn || power.isIgnoringBatteryOptimizations(packageName) ||
            prefs.getBoolean(BATTERY_EXEMPTION_ASKED, false)
        ) {
            return
        }
        prefs.edit().putBoolean(BATTERY_EXEMPTION_ASKED, true).apply()
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    App(null)
}
