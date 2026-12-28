package org.yapyap.gui.platform

import android.app.Activity
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * One system or app screen that is started for an answer, run through the activity on screen: the process holds the
 * request, and MainActivity calls [register] as each instance is created. One runs at a time. The answer is the
 * screen's result, null when the user left it without one or the activity went away; one that arrives after its
 * caller is gone is dropped, so it suits only results that need no cleaning up. Main thread only.
 */
internal class IntentRequest {
    private var launcher: ActivityResultLauncher<Intent>? = null
    private var waiter: CancellableContinuation<Intent?>? = null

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

    /**
     * Starts [screen] and waits for its answer; null at once while another request waits. Throws without an activity, and
     * when the screen cannot be started.
     */
    suspend fun ask(screen: Intent): Intent? {
        val start = checkNotNull(launcher) { "No activity on screen to ask from" }
        if (waiter?.isActive == true) return null
        return suspendCancellableCoroutine { waiting ->
            waiter = waiting
            try {
                start.launch(screen)
            } catch (e: Exception) {
                waiter = null
                throw e
            }
        }
    }

    private fun answer(result: Intent?) {
        val waiting = waiter
        waiter = null
        if (waiting?.isActive == true) waiting.resume(result)
    }
}
