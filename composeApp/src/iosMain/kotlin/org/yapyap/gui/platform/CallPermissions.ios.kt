package org.yapyap.gui.platform

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaType
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.requestAccessForMediaType
import kotlin.coroutines.resume

actual suspend fun askCallPermissions(): Boolean = ask(AVMediaTypeAudio)

actual suspend fun askCameraPermission(): Boolean = ask(AVMediaTypeVideo)

/** iOS shows its question once and answers for the user from then on. */
private suspend fun ask(media: AVMediaType): Boolean = suspendCancellableCoroutine { asked ->
    AVCaptureDevice.requestAccessForMediaType(media) { granted -> asked.resume(granted) }
}
