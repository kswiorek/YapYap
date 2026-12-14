package org.yapyap.gui.platform

import android.Manifest
import android.os.Build

actual suspend fun askCallPermissions(): Boolean {
    val wanted = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
    }
    PermissionRequests.request(wanted)
    return PermissionRequests.granted(Manifest.permission.RECORD_AUDIO)
}
