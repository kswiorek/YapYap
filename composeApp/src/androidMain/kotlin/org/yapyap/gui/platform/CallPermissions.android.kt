package org.yapyap.gui.platform

import android.Manifest

actual suspend fun askCallPermissions(): Boolean {
    PermissionRequests.request(listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT))
    return PermissionRequests.granted(Manifest.permission.RECORD_AUDIO)
}

actual suspend fun askCameraPermission(): Boolean {
    PermissionRequests.request(listOf(Manifest.permission.CAMERA))
    return PermissionRequests.granted(Manifest.permission.CAMERA)
}
