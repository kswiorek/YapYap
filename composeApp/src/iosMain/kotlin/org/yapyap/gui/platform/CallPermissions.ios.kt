package org.yapyap.gui.platform

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.requestAccessForMediaType
import kotlin.coroutines.resume

/** iOS shows its question once and answers for the user from then on. */
actual suspend fun askCallPermissions(): Boolean = suspendCancellableCoroutine { asked ->
    AVCaptureDevice.requestAccessForMediaType(AVMediaTypeAudio) { granted -> asked.resume(granted) }
}
