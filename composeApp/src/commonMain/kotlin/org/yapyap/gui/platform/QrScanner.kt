package org.yapyap.gui.platform

/** What a QR scan returned: the scanned text, a declined camera permission, or a cancelled scan. */
sealed interface QrScanResult {
    data class Scanned(val text: String) : QrScanResult
    data object Cancelled : QrScanResult
    data object PermissionDenied : QrScanResult
}

/** The platform's QR scanner; [scan] opens its camera screen and returns what it decoded. */
fun interface QrScanner {
    suspend fun scan(): QrScanResult
}

/** The platform's QR scanner, or null where there is no camera or scanner (the desktop and iOS for now). */
expect fun scanQr(): QrScanner?
