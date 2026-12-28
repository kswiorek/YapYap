package org.yapyap.gui.platform

import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.activity.ComponentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.NodeService
import org.yapyap.media.ScreenCaptureAccess
import kotlin.time.Duration.Companion.seconds

/**
 * The system's "share your screen" dialog, an [IntentRequest] MainActivity registers. A granted recording may start only while a `mediaProjection`
 * foreground service runs, so [NodeService] follows [recording] and answers with [serviceReady].
 */
object ScreenCaptureRequests {
    private val request = IntentRequest()

    private val recordingMutable = MutableStateFlow(false)

    /** A screen recording is granted or runs. */
    val recording: StateFlow<Boolean> = recordingMutable.asStateFlow()

    private val service = MutableStateFlow(false)

    /** Call it before the activity starts (in `onCreate`). */
    fun register(activity: ComponentActivity) = request.register(activity)

    /** [NodeService] runs in the foreground with the type a recording needs, or no longer does. */
    fun serviceReady(ready: Boolean) {
        service.value = ready
    }

    /** [ScreenCaptureAccess.ask]. */
    internal suspend fun ask(): Intent? = withContext(Dispatchers.Main) {
        val context = appContext()
        val dialog = context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()
        val grant = request.ask(dialog) ?: return@withContext null
        recordingMutable.value = true
        try {
            NodeService.start(context)
            withTimeout(SERVICE_START) { service.first { it } }
        } catch (e: Throwable) {
            ended()
            throw e
        }
        grant
    }

    /** [ScreenCaptureAccess.ended]. */
    internal fun ended() {
        recordingMutable.value = false
    }

    /** Android's own limit for a started service to come to the foreground is 10 seconds. */
    private val SERVICE_START = 10.seconds
}

/** [ScreenCaptureRequests] as the core asks for it; apart, since `:androidApp` registers the requests and sees no core type. */
internal object SystemScreenCapture : ScreenCaptureAccess {
    override suspend fun ask(): Intent? = ScreenCaptureRequests.ask()
    override fun ended() = ScreenCaptureRequests.ended()
}
