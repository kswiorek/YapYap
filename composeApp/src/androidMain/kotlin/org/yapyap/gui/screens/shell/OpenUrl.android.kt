package org.yapyap.gui.screens.shell

import android.content.Intent
import android.net.Uri
import org.yapyap.YapYapApplication
import org.yapyap.gui.session.runGuarded

actual fun openUrl(url: String) {
    val context = YapYapApplication.appContext ?: return
    // The application context has no task of its own, so the browser must start in a new one.
    // No handler installed (ActivityNotFoundException): nothing the user could act on.
    runGuarded {
        context.startActivity(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(url)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
