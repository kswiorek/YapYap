package org.yapyap.gui.screens.setup

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import org.yapyap.YapYapApplication

actual fun copyToClipboard(text: String) {
    val context = YapYapApplication.appContext ?: return
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(null, text))
}
