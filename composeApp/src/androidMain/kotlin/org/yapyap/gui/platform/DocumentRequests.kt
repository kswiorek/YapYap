package org.yapyap.gui.platform

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.yapyap.YapYapApplication
import org.yapyap.gui.session.runGuarded
import kotlin.coroutines.resume

/**
 * The system screens the file actions run through the activity on screen: the document and photo pickers, the save
 * dialog and the app that views a file. [registerSystemScreens] calls [register] as each activity is created, so the launchers are that
 * instance's, and a result that lands after the activity was recreated reaches the new instance's launcher.
 *
 * Whoever asked may be gone by then: the composition that waited ended with its activity, or the process died while
 * the picker was open. Such a result is unclaimed. Picked documents go to the `unclaimed` handler, which offers them
 * as a share, so the user picks the room again rather than losing them; a created document is deleted, since nothing
 * will write it. The requests throw while no activity is registered.
 */
internal object DocumentRequests {
    private class Registered(
        val activity: ComponentActivity,
        val open: ActivityResultLauncher<Array<String>>,
        val photos: ActivityResultLauncher<PickVisualMediaRequest>,
        val create: ActivityResultLauncher<NewDocument>,
    )

    // Touched on the main thread only: the launchers' callbacks run there, and every request switches to it.
    private var current: Registered? = null
    // A waiter stops being active the moment its caller is cancelled, which happens before the recreated activity
    // delivers the result: that is how a result knows it is unclaimed.
    private var picking: CancellableContinuation<List<Uri>>? = null
    private var creating: CancellableContinuation<Uri?>? = null

    /**
     * Registers [activity]'s launchers; call it before the activity starts (in `onCreate`). [unclaimed] takes the
     * documents picked for a request that is gone.
     */
    fun register(activity: ComponentActivity, unclaimed: (List<Uri>) -> Unit) {
        val picked = { uris: List<Uri> ->
            val waiting = picking
            picking = null
            if (waiting?.isActive == true) {
                waiting.resume(uris)
            } else if (uris.isNotEmpty()) {
                unclaimed(uris)
            }
        }
        val open = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), picked)
        val photos = activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(), picked)
        val create = activity.registerForActivityResult(CreateTypedDocument) { uri ->
            val waiting = creating
            creating = null
            if (waiting?.isActive == true) {
                waiting.resume(uri)
            } else if (uri != null) {
                runGuarded { DocumentsContract.deleteDocument(activity.contentResolver, uri) }
            }
        }
        val registered = Registered(activity, open, photos, create)
        current = registered
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (current === registered) current = null
            }
        })
    }

    /** The documents the user picks, of [mimeTypes] (any type by default), several at once; empty when they cancel. */
    suspend fun openDocuments(mimeTypes: Array<String> = arrayOf("*/*")): List<Uri> =
        pick { open.launch(mimeTypes) }

    /** The photos and videos the user picks, several at once; empty when they cancel. */
    suspend fun openPhotos(): List<Uri> = pick {
        photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    private suspend fun pick(launch: Registered.() -> Unit): List<Uri> = withContext(Dispatchers.Main) {
        val registered = registered()
        suspendCancellableCoroutine { waiting ->
            picking?.cancel()
            picking = waiting
            registered.launch()
        }
    }

    /** A new document the user names and places, offered as [name] of [mimeType]; null when they cancel. */
    suspend fun createDocument(name: String, mimeType: String): Uri? = withContext(Dispatchers.Main) {
        val launcher = registered().create
        suspendCancellableCoroutine { waiting ->
            creating?.cancel()
            creating = waiting
            launcher.launch(NewDocument(name, mimeType))
        }
    }

    /**
     * Starts [intent] from the activity on screen, so the app it opens stacks over this one and back returns here;
     * without one, in a task of its own. Throws `ActivityNotFoundException` when no app handles it.
     */
    suspend fun start(intent: Intent) = withContext(Dispatchers.Main) {
        val activity = current?.activity
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            appContext().startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun registered(): Registered = checkNotNull(current) { "No activity to show the document screens" }
}

/** The application context; the file actions run only once the application has started. */
internal fun appContext(): Context = checkNotNull(YapYapApplication.appContext) { "The application has not started" }

internal data class NewDocument(val name: String, val mimeType: String)

/** `ACTION_CREATE_DOCUMENT` with the file's own type, so the provider keeps the name's extension for it. */
private object CreateTypedDocument : ActivityResultContract<NewDocument, Uri?>() {
    override fun createIntent(context: Context, input: NewDocument): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.mimeType)
            .putExtra(Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.data?.takeIf { resultCode == Activity.RESULT_OK }
}
