package org.yapyap.gui.platform

import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * The system's permission dialog, run through the activity on screen like [DocumentRequests]:
 * [registerSystemScreens] calls [register] as each activity is created. Requests are queued and asked one dialog at a time on the main thread;
 * an answer whose caller is gone completes nobody, and activity destruction resumes every waiter (the system has
 * already recorded the answer for a dialog it showed).
 */
object PermissionRequests {
    private class Pending(
        val permissions: Array<String>,
        val waiter: CancellableContinuation<Unit>,
    )

    // Touched on the main thread only: the launcher's callback runs there, and every request switches to it.
    private var launcher: ActivityResultLauncher<Array<String>>? = null
    private var asking: Pending? = null
    private val queue = ArrayDeque<Pending>()

    /** Registers [activity]'s launcher; call it before the activity starts (in `onCreate`). */
    internal fun register(activity: ComponentActivity) {
        failPending()
        val registered = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            finishAsking()
        }
        launcher = registered
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (launcher === registered) {
                    launcher = null
                    failPending()
                }
            }
        })
    }

    private fun launchNext() {
        if (asking != null) return
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (!next.waiter.isActive) continue
            val asker = launcher
            if (asker == null) {
                if (next.waiter.isActive) next.waiter.resumeIfActive()
                continue
            }
            asking = next
            try {
                asker.launch(next.permissions)
                return
            } catch (_: Exception) {
                asking = null
                next.waiter.resumeIfActive()
            }
        }
    }

    private fun finishAsking() {
        val done = asking
        asking = null
        done?.waiter?.resumeIfActive()
        launchNext()
    }

    private fun failPending() {
        asking?.waiter?.resumeIfActive()
        asking = null
        while (queue.isNotEmpty()) queue.removeFirst().waiter.resumeIfActive()
    }

    private fun CancellableContinuation<Unit>.resumeIfActive() {
        if (isActive) resume(Unit) { _, _, _ -> }
    }

    /**
     * Asks for those of [permissions] not granted yet and returns once the user answered: at once when all are
     * granted, or when no activity is on screen to ask from.
     */
    suspend fun request(permissions: List<String>) = withContext(Dispatchers.Main) {
        val missing = permissions.filter { !granted(it) }
        if (missing.isEmpty() || launcher == null) return@withContext
        suspendCancellableCoroutine<Unit> { waiting ->
            val pending = Pending(missing.toTypedArray(), waiting)
            waiting.invokeOnCancellation {
                if (asking !== pending) queue.remove(pending)
            }
            queue.addLast(pending)
            launchNext()
        }
    }

    fun granted(permission: String): Boolean =
        appContext().checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
