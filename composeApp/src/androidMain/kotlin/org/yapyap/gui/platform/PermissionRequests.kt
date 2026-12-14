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
import kotlin.coroutines.resume

/**
 * The system's permission dialog, run through the activity on screen like [DocumentRequests]: MainActivity calls
 * [register] as each instance is created. A request waits on a cancellable continuation; an answer whose request is
 * gone needs no handling, as the system has already recorded it.
 */
object PermissionRequests {
    // Touched on the main thread only: the launcher's callback runs there, and every request switches to it.
    private var launcher: ActivityResultLauncher<Array<String>>? = null
    private var asking: CancellableContinuation<Unit>? = null

    /** Registers [activity]'s launcher; call it before the activity starts (in `onCreate`). */
    fun register(activity: ComponentActivity) {
        val registered = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val waiting = asking
            asking = null
            if (waiting?.isActive == true) waiting.resume(Unit)
        }
        launcher = registered
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (launcher === registered) launcher = null
            }
        })
    }

    /**
     * Asks for those of [permissions] not granted yet and returns once the user answered: at once when all are
     * granted, or when no activity is on screen to ask from.
     */
    suspend fun request(permissions: List<String>) = withContext(Dispatchers.Main) {
        val missing = permissions.filter { !granted(it) }
        val asker = launcher
        if (missing.isEmpty() || asker == null) return@withContext
        suspendCancellableCoroutine { waiting ->
            asking?.cancel()
            asking = waiting
            asker.launch(missing.toTypedArray())
        }
    }

    fun granted(permission: String): Boolean =
        appContext().checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
