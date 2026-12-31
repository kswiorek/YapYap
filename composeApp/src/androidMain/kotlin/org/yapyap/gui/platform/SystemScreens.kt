package org.yapyap.gui.platform

import android.net.Uri
import androidx.activity.ComponentActivity

/**
 * Registers [activity] for every system screen the app asks through the activity on screen: documents, permissions, the
 * QR scanner, screen capture and the question whether to install an update. Call it before the activity starts (in
 * `onCreate`). [unclaimedDocuments] takes the documents picked for a request that is gone ([DocumentRequests]).
 */
fun registerSystemScreens(activity: ComponentActivity, unclaimedDocuments: (List<Uri>) -> Unit) {
    DocumentRequests.register(activity, unclaimedDocuments)
    PermissionRequests.register(activity)
    QrScanRequests.register(activity)
    ScreenCaptureRequests.register(activity)
    InstallConfirmation.register(activity)
}
