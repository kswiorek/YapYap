@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import org.jetbrains.compose.resources.getString
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureMetadataOutputObjectsDelegateProtocol
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataMachineReadableCodeObject
import platform.AVFoundation.AVMetadataObjectTypeQRCode
import platform.AVFoundation.requestAccessForMediaType
import platform.UIKit.NSLayoutConstraint
import platform.UIKit.UIAction
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeSystem
import platform.UIKit.UIColor
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UIModalPresentationFullScreen
import platform.UIKit.UIViewController
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import platform.posix.QOS_CLASS_USER_INITIATED
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel

actual fun scanQr(): QrScanner? = QrScanner(::scanWithCamera)

private suspend fun scanWithCamera(): QrScanResult {
    val allowed = suspendCancellableCoroutine { waiting ->
        AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted -> waiting.resumeOrElse(granted) {} }
    }
    if (!allowed) return QrScanResult.PermissionDenied
    val cancel = getString(Res.string.common_cancel)
    return withContext(Dispatchers.Main) {
        val camera = QrCamera()
        try {
            val text = suspendCancellableCoroutine { waiting ->
                val screen = QrScanScreen(camera, cancel) { waiting.resumeOrElse(null) {} }
                camera.onText = { waiting.resumeOrElse(it) {} }
                waiting.invokeOnCancellation { screen.close() }
                camera.screen = screen
                SystemScreens.present(screen)
            }
            if (text == null) QrScanResult.Cancelled else QrScanResult.Scanned(text)
        } finally {
            camera.screen?.close()
        }
    }
}

/** The camera reading QR codes; it reports the first text it reads to [onText]. Main thread only. */
private class QrCamera : NSObject(), AVCaptureMetadataOutputObjectsDelegateProtocol {
    val session = AVCaptureSession()
    var onText: (String) -> Unit = {}
    var screen: QrScanScreen? = null

    init {
        val device = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: throw IOException("No camera")
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, error = null)
        val output = AVCaptureMetadataOutput()
        if (input == null || !session.canAddInput(input) || !session.canAddOutput(output)) {
            throw IOException("The camera cannot be used")
        }
        session.addInput(input)
        session.addOutput(output)
        output.setMetadataObjectsDelegate(this, dispatch_get_main_queue())
        // Known to the output only once it is part of the session.
        output.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)
    }

    override fun captureOutput(
        output: AVCaptureOutput,
        didOutputMetadataObjects: List<*>,
        fromConnection: AVCaptureConnection,
    ) {
        didOutputMetadataObjects.filterIsInstance<AVMetadataMachineReadableCodeObject>()
            .firstNotNullOfOrNull { it.stringValue }?.let(onText)
    }
}

/** What the camera sees, full screen, with a [cancel] button. */
private class QrScanScreen(
    private val camera: QrCamera,
    private val cancel: String,
    private val onCancel: () -> Unit,
) : UIViewController(nibName = null, bundle = null) {
    private val preview = AVCaptureVideoPreviewLayer(session = camera.session)

    init {
        modalPresentationStyle = UIModalPresentationFullScreen
    }

    override fun viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor.blackColor
        preview.videoGravity = AVLayerVideoGravityResizeAspectFill
        view.layer.addSublayer(preview)
        val button = UIButton.buttonWithType(UIButtonTypeSystem)
        button.setTitle(cancel, forState = UIControlStateNormal)
        button.tintColor = UIColor.whiteColor
        button.addAction(UIAction.actionWithHandler { onCancel() }, forControlEvents = UIControlEventTouchUpInside)
        button.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(button)
        val safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activateConstraints(
            listOf(
                button.centerXAnchor.constraintEqualToAnchor(safe.centerXAnchor),
                button.bottomAnchor.constraintEqualToAnchor(safe.bottomAnchor, constant = -16.0),
                button.heightAnchor.constraintGreaterThanOrEqualToConstant(48.0),
                button.widthAnchor.constraintGreaterThanOrEqualToConstant(96.0),
            ),
        )
        // Starting blocks until the camera delivers.
        val session = camera.session
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED.convert(), 0u)) { session.startRunning() }
    }

    override fun viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview.setFrame(view.bounds)
    }

    /** Turns the camera off and closes the screen; again does nothing. */
    fun close() {
        val session = camera.session
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED.convert(), 0u)) { session.stopRunning() }
        if (presentingViewController != null) dismissViewControllerAnimated(true, completion = null)
    }
}
