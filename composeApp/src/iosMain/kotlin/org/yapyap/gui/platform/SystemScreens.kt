@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import platform.Foundation.NSURL
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerConfigurationAssetRepresentationModeCompatible
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.QuickLook.QLPreviewController
import platform.QuickLook.QLPreviewControllerDataSourceProtocol
import platform.QuickLook.QLPreviewControllerDelegateProtocol
import platform.QuickLook.QLPreviewItemProtocol
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIViewController
import platform.UIKit.UIWindowScene
import platform.UIKit.modalInPresentation
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSInteger
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * The system screens the file actions show over the app: the document picker, the photo picker, the save dialog and
 * the preview. Whoever asked may be gone when the user is done; a file picked then is deleted, since iOS handed the app
 * a copy that nothing will read. The requests throw while the app shows no window.
 */
object SystemScreens {
    // iOS holds a screen's delegate weakly, so the one on screen is kept here. Touched on the main thread only.
    private var delegate: NSObject? = null

    /** Copies of the documents the user picks, of [types]; empty when they cancel. */
    suspend fun openDocuments(types: List<UTType>, multiple: Boolean): List<Path> = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
            picker.allowsMultipleSelection = multiple
            picker.delegate = DocumentPicker(PickedFiles::take) { picked ->
                delegate = null
                waiting.resumeOrElse(picked) { PickedFiles.delete(picked) }
            }.also { delegate = it }
            present(picker)
        }
    }

    /** The photos and videos the user picks, or only photos; empty when they cancel. */
    suspend fun pickPhotos(multiple: Boolean, imagesOnly: Boolean): List<PHPickerResult> =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { waiting ->
                val configuration = PHPickerConfiguration().apply {
                    selectionLimit = if (multiple) 0 else 1
                    // JPEG and H.264 rather than Apple's own formats, which the other platforms cannot show.
                    preferredAssetRepresentationMode = PHPickerConfigurationAssetRepresentationModeCompatible
                    if (imagesOnly) filter = PHPickerFilter.imagesFilter
                }
                val picker = PHPickerViewController(configuration)
                // Swiping the sheet away tells the delegate nothing, so it closes by its buttons only.
                picker.modalInPresentation = true
                picker.delegate = PhotoPicker { picked ->
                    delegate = null
                    picker.dismissViewControllerAnimated(true, completion = null)
                    waiting.resumeOrElse(picked) {}
                }.also { delegate = it }
                present(picker)
            }
        }

    /** Whether the user placed a copy of [file], under its own name. */
    suspend fun export(file: Path): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val picker = UIDocumentPickerViewController(forExportingURLs = listOf(file.toUrl()), asCopy = true)
            picker.delegate = DocumentPicker(take = { it }) { placed ->
                delegate = null
                waiting.resumeOrElse(placed.isNotEmpty()) {}
            }.also { delegate = it }
            present(picker)
        }
    }

    /** Shows [file] in the system's preview, which can also share it, until the user closes it. */
    suspend fun preview(file: Path): Unit = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val screen = QLPreviewController()
            val source = Preview(file.toUrl()) {
                delegate = null
                waiting.resumeOrElse(Unit) {}
            }.also { delegate = it }
            screen.dataSource = source
            screen.delegate = source
            present(screen)
        }
    }

    /** The index of the one of [options] the user picks, or null when they [cancel]. */
    suspend fun choose(title: String, options: List<String>, cancel: String): Int? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val alert = UIAlertController.alertControllerWithTitle(title, null, UIAlertControllerStyleAlert)
            options.forEachIndexed { index, option ->
                alert.addAction(
                    UIAlertAction.actionWithTitle(option, UIAlertActionStyleDefault) { waiting.resumeOrElse(index) {} },
                )
            }
            alert.addAction(
                UIAlertAction.actionWithTitle(cancel, UIAlertActionStyleCancel) { waiting.resumeOrElse(null) {} },
            )
            present(alert)
        }
    }

    /** Shows [screen] over whatever the app shows now. Main thread only. */
    internal fun present(screen: UIViewController) {
        val scenes = UIApplication.sharedApplication.connectedScenes.filterIsInstance<UIWindowScene>()
        val scene = scenes.firstOrNull { it.activationState == UISceneActivationStateForegroundActive }
            ?: scenes.firstOrNull()
        var top = checkNotNull(scene?.keyWindow?.rootViewController) { "No window to show a system screen over" }
        while (true) top = top.presentedViewController?.takeUnless { it.beingDismissed } ?: break
        top.presentViewController(screen, animated = true, completion = null)
    }
}

/** Hands [value] to the waiting caller, or to [unclaimed] when it is gone. */
internal fun <T> CancellableContinuation<T>.resumeOrElse(value: T, unclaimed: () -> Unit) {
    if (isActive) resume(value) else unclaimed()
}

internal fun Path.toUrl(): NSURL = NSURL.fileURLWithPath(toString())

private class DocumentPicker(
    private val take: (List<Path>) -> List<Path>,
    private val onDone: (List<Path>) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) =
        onDone(take(didPickDocumentsAtURLs.mapNotNull { url -> (url as? NSURL)?.path?.let(::Path) }))

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = onDone(emptyList())
}

private class PhotoPicker(
    private val onDone: (List<PHPickerResult>) -> Unit,
) : NSObject(), PHPickerViewControllerDelegateProtocol {
    override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) =
        onDone(didFinishPicking.filterIsInstance<PHPickerResult>())
}

private class Preview(
    file: NSURL,
    private val onClosed: () -> Unit,
) : NSObject(), QLPreviewControllerDataSourceProtocol, QLPreviewControllerDelegateProtocol {
    private val item = PreviewItem(file)

    override fun numberOfPreviewItemsInPreviewController(controller: QLPreviewController): NSInteger = 1

    override fun previewController(
        controller: QLPreviewController,
        previewItemAtIndex: NSInteger,
    ): QLPreviewItemProtocol = item

    override fun previewControllerDidDismiss(controller: QLPreviewController) = onClosed()
}

private class PreviewItem(private val file: NSURL) : NSObject(), QLPreviewItemProtocol {
    override fun previewItemURL(): NSURL = file
}
