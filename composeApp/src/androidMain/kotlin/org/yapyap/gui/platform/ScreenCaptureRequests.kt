package org.yapyap.gui.platform

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.NodeService
import org.yapyap.media.ScreenCaptureAccess
import kotlin.time.Duration.Companion.seconds

/**
 * The system's "share your screen" dialog, run through the activity on screen like [PermissionRequests]: MainActivity
 * calls [register] as each instance is created. A granted recording may start only while a `mediaProjection`
 * foreground service runs, so [NodeService] follows [recording] and answers with [serviceReady].
 */
object ScreenCaptureRequests {
    // Touched on the main thread only.
    private var launcher: ActivityResultLauncher<Intent>? = null
    private var waiter: CancellableContinuation<Intent?>? = null

    private val recordingMutable = MutableStateFlow(false)

    /** A screen recording is granted or runs. */
    val recording: StateFlow<Boolean> = recordingMutable.asStateFlow()

    private val service = MutableStateFlow(false)

    /** Registers [activity]'s launcher; call it before the activity starts (in `onCreate`). */
    fun register(activity: ComponentActivity) {
        answer(null)
        val registered = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            answer(result.data.takeIf { result.resultCode == Activity.RESULT_OK })
        }
        launcher = registered
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (launcher !== registered) return
                launcher = null
                answer(null)
            }
        })
    }

    private fun answer(grant: Intent?) {
        val waiting = waiter
        waiter = null
        if (waiting?.isActive == true) waiting.resume(grant) { _, _, _ -> }
    }

    /** [NodeService] runs in the foreground with the type a recording needs, or no longer does. */
    fun serviceReady(ready: Boolean) {
        service.value = ready
    }

    /** [ScreenCaptureAccess.ask]. */
    internal suspend fun ask(): Intent? = withContext(Dispatchers.Main) {
        val asker = checkNotNull(launcher) { "No activity on screen to ask from" }
        val context = appContext()
        val dialog = context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()
        val grant = suspendCancellableCoroutine<Intent?> { waiting ->
            answer(null)
            waiter = waiting
            asker.launch(dialog)
        } ?: return@withContext null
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
