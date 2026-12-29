package org.yapyap.gui.platform

import android.content.Intent
import androidx.activity.ComponentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.runGuarded

/** The camera scanner, an [IntentRequest] on the activity on screen ([registerSystemScreens]). A scan that cannot start counts as cancelled. */
internal object QrScanRequests {
    private val request = IntentRequest()

    /** Call it before the activity starts (in `onCreate`). */
    fun register(activity: ComponentActivity) = request.register(activity)

    suspend fun scan(): QrScanResult = withContext(Dispatchers.Main) {
        val result = runGuarded { request.ask(Intent(appContext(), QrScanActivity::class.java)) }.getOrNull()
        val text = result?.getStringExtra(QrScanActivity.EXTRA_TEXT)
        if (text == null) QrScanResult.Cancelled else QrScanResult.Scanned(text)
    }
}
