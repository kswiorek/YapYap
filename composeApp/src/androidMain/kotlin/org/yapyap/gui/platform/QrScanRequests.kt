package org.yapyap.gui.platform

import android.app.Activity
import android.content.Intent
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
 * The camera scanner's process-level result bridge, registered by MainActivity like [DocumentRequests]. One scan
 * runs at a time: a second request while one is waiting returns [QrScanResult.Cancelled]. A result that arrives
 * after its caller is gone is a decoded string with no side effect, so it is dropped.
 */
object QrScanRequests {
    // Touched on the main thread only.
    private var launcher: ActivityResultLauncher<Intent>? = null
    private var waiting: CancellableContinuation<String?>? = null

    fun register(activity: ComponentActivity) {
        waiting?.let { pending ->
            waiting = null
            if (pending.isActive) pending.resume(null)
        }
        val registered = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val pending = waiting
            waiting = null
            if (pending?.isActive == true) {
                pending.resume(
                    result.data?.getStringExtra(QrScanActivity.EXTRA_TEXT).takeIf { result.resultCode == Activity.RESULT_OK },
                )
            }
        }
        launcher = registered
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (launcher === registered) {
                    launcher = null
                    val pending = waiting
                    waiting = null
                    if (pending?.isActive == true) pending.resume(null)
                }
            }
        })
    }

    suspend fun scan(): QrScanResult = withContext(Dispatchers.Main) {
        val start = launcher ?: return@withContext QrScanResult.Cancelled
        if (waiting?.isActive == true) return@withContext QrScanResult.Cancelled
        val text = suspendCancellableCoroutine<String?> { waitingFor ->
            waiting = waitingFor
            waitingFor.invokeOnCancellation { if (waiting === waitingFor) waiting = null }
            try {
                start.launch(Intent(appContext(), QrScanActivity::class.java))
            } catch (_: Exception) {
                if (waiting === waitingFor) waiting = null
                if (waitingFor.isActive) waitingFor.resume(null)
            }
        }
        if (text == null) QrScanResult.Cancelled else QrScanResult.Scanned(text)
    }
}
