@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import platform.Foundation.NSData
import platform.Foundation.dataWithContentsOfFile
import platform.PhotosUI.PHPickerResult
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.UniformTypeIdentifiers.UTTypeMovie
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.pick_source_files
import yapyap.composeapp.generated.resources.pick_source_photos
import yapyap.composeapp.generated.resources.pick_source_title

/** The system's preview, which also offers the apps that open [name]'s type. */
actual suspend fun openFile(source: FileSource, name: String, mimeType: String?) =
    withNamedFile(source, name) { SystemScreens.preview(it) }

actual suspend fun saveFileCopy(source: FileSource, suggestedName: String, mimeType: String?): Boolean =
    withNamedFile(source, suggestedName) { SystemScreens.export(it) }

actual suspend fun pickFiles(): List<LocalFile> {
    val picked = SystemScreens.openDocuments(listOf(UTTypeItem), multiple = true)
    return withContext(Dispatchers.IO) { picked.mapNotNull(::localFile) }
}

actual suspend fun pickPhotos(): List<LocalFile> {
    val picked = photos(multiple = true, imagesOnly = false)
    return withContext(Dispatchers.IO) { picked.mapNotNull(::localFile) }
}

/** Asks first whether to look in Photos or in Files: iOS has a picker for each. */
actual suspend fun pickImage(): LocalFile? {
    val fromPhotos = choosePhotos() ?: return null
    val picked = if (fromPhotos) {
        photos(multiple = false, imagesOnly = true)
    } else {
        SystemScreens.openDocuments(PICKABLE_IMAGE_TYPES, multiple = false)
    }
    return withContext(Dispatchers.IO) { picked.firstOrNull()?.let(::localFile) }
}

/** Only a push gateway's settings pick a text file, and a phone runs no gateway (`Capabilities.hostsServices`). */
actual suspend fun pickTextFile(title: String, filterName: String, extensions: List<String>, maxBytes: Long): String? =
    throw UnsupportedOperationException("A phone runs no push gateway")

actual suspend fun copyImageToClipboard(source: FileSource, name: String, mimeType: String?) {
    val path = source.storedPath()
    val type = mimeType?.let { UTType.typeWithMIMEType(it) } ?: throw IOException("No picture type")
    val picture = withContext(Dispatchers.IO) { NSData.dataWithContentsOfFile(path.toString()) }
        ?: throw IOException("Cannot read the picture")
    UIPasteboard.generalPasteboard.setData(picture, forPasteboardType = type.identifier)
}

/** A picture copied from a web page has its address beside it, which counts as text too. */
actual fun clipboardHasFiles(): Boolean {
    val held = UIPasteboard.generalPasteboard
    return held.hasImages && (!held.hasStrings || held.hasURLs)
}

/** The picture as it was copied; one in a format that messages don't show (HEIC) as a PNG. */
actual suspend fun readClipboardFiles(): List<LocalFile> = withContext(Dispatchers.IO) {
    val held = UIPasteboard.generalPasteboard
    val (extension, picture) = PICKABLE_IMAGE_TYPES.firstNotNullOfOrNull { type ->
        held.dataForPasteboardType(type.identifier)?.let { (type.preferredFilenameExtension ?: "png") to it }
    } ?: held.image?.let { UIImagePNGRepresentation(it) }?.let { "png" to it }
        ?: throw IOException("Cannot read the picture")
    listOfNotNull(localFile(PickedFiles.write("image.$extension", picture)))
}

@Composable
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier = this

private val PICKABLE_IMAGE_TYPES = PICKABLE_IMAGE_EXTENSIONS.mapNotNull { UTType.typeWithFilenameExtension(it) }

/** Whether the user picks from Photos (true) or Files; null when they cancel. */
private suspend fun choosePhotos(): Boolean? {
    val choice = SystemScreens.choose(
        title = getString(Res.string.pick_source_title),
        options = listOf(getString(Res.string.pick_source_photos), getString(Res.string.pick_source_files)),
        cancel = getString(Res.string.common_cancel),
    )
    return choice?.let { it == 0 }
}

/** Copies of what the user picks in Photos; one that cannot be read (still in iCloud, no network) is left out. */
private suspend fun photos(multiple: Boolean, imagesOnly: Boolean): List<Path> =
    SystemScreens.pickPhotos(multiple, imagesOnly).mapNotNull { runGuarded { copyOf(it) }.getOrNull() }

/** iOS deletes the file it hands over as soon as its callback returns, so it is taken there. */
private suspend fun copyOf(photo: PHPickerResult): Path = suspendCancellableCoroutine { waiting ->
    val provider = photo.itemProvider
    val offered = provider.registeredTypeIdentifiers.filterIsInstance<String>()
    val type = (PICKABLE_IMAGE_TYPES + UTTypeMovie).map { it.identifier }
        .firstOrNull { it in offered || provider.hasItemConformingToTypeIdentifier(it) }
        ?: offered.first()
    provider.loadFileRepresentationForTypeIdentifier(type) { url, error ->
        val taken = runCatching {
            val file = url?.path ?: throw IOException(error?.localizedDescription ?: "No file for the photo")
            PickedFiles.take(Path(file))
        }
        if (waiting.isActive) waiting.resumeWith(taken) else taken.onSuccess { PickedFiles.delete(listOf(it)) }
    }
}

/** A copy of the app's own, which the next launch deletes, so it is sent as a copy. */
internal fun localFile(file: Path): LocalFile? {
    val size = SystemFileSystem.metadataOrNull(file)?.size ?: return null
    return LocalFile(
        name = file.name,
        mimeType = UTType.typeWithFilenameExtension(file.name.substringAfterLast('.', ""))?.preferredMIMEType,
        sizeBytes = size,
        source = FileSource.LocalPath(file),
        copyOnly = true,
    )
}

private suspend fun <T> withNamedFile(source: FileSource, name: String, use: suspend (Path) -> T): T {
    val stored = source.storedPath()
    val named = withContext(Dispatchers.IO) { PickedFiles.named(stored, name) }
    try {
        return use(named)
    } finally {
        PickedFiles.delete(listOf(named))
    }
}

private fun FileSource.storedPath(): Path = when (this) {
    is FileSource.LocalPath -> path
    is FileSource.ContentUri -> throw IOException("Content URIs are not supported on this platform")
}
