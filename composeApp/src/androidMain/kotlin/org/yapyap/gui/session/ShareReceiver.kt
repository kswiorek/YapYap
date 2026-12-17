package org.yapyap.gui.session

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.yapyap.gui.platform.appContext
import org.yapyap.gui.platform.localFile

/**
 * Takes what another app shared through the share sheet (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`) and waits for the
 * shell to ask which room it goes to ([YapSession.incomingShare]): its content URIs as files, its text for the
 * composer. The read grant lasts while the receiving activity lives, so the files are copy-only. Any other intent is
 * ignored, and so is a share replayed from recents, whose grant is gone.
 */
object ShareIntents {
    fun receive(session: YapSession, intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        if (RoomIntents.isReplayed(intent)) return
        val uris = sharedStreams(intent).filter { it.scheme == ContentResolver.SCHEME_CONTENT }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        offer(session, uris, text)
    }

    /** Offers [uris] (and [text] for the composer) as a share, the room to be picked; nothing when both are empty. */
    fun offer(session: YapSession, uris: List<Uri>, text: String? = null) {
        if (uris.isEmpty() && text == null) return
        session.scope.launch(Dispatchers.IO) {
            val resolver = appContext().contentResolver
            val files = uris.mapNotNull { resolver.localFile(it) }
            if (files.isNotEmpty() || text != null) session.share(IncomingShare(files, text))
        }
    }

    private fun sharedStreams(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            IntentCompat.getParcelableExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java
            )
        )

        else -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
    }
}
