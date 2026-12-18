package org.yapyap.gui.platform

import android.Manifest
import android.content.pm.PackageManager

actual fun scanQr(): QrScanner? =
    if (!appContext().packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
        null
    } else {
        object : QrScanner {
            override suspend fun scan(): QrScanResult {
                if (!PermissionRequests.granted(Manifest.permission.CAMERA)) {
                    PermissionRequests.request(listOf(Manifest.permission.CAMERA))
                }
                if (!PermissionRequests.granted(Manifest.permission.CAMERA)) return QrScanResult.PermissionDenied
                return QrScanRequests.scan()
            }
        }
    }
