package org.yapyap.gui.platform

import android.content.Intent
import androidx.activity.ComponentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The system's own screens on the way to installing an update, an [IntentRequest] on the activity on screen
 * ([registerSystemScreens]): whether YapYap may install apps, and whether to install this one. Part of the app's task, so
 * whoever leaves one finds it again on coming back. The system knows the answer, not this.
 */
object InstallConfirmation {
    private val request = IntentRequest()

    /** Call it before the activity starts (in `onCreate`). */
    internal fun register(activity: ComponentActivity) = request.register(activity)

    /** Shows [question] until it is closed. Throws without an activity on screen. */
    suspend fun show(question: Intent) {
        withContext(Dispatchers.Main) { request.ask(question) }
    }
}
