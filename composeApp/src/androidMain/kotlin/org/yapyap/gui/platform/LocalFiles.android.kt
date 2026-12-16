package org.yapyap.gui.platform

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A stored file opens through [StoredFileProvider]; a picked one by its own content URI, whose read grant the
 * viewing app receives with the intent.
 */
actual suspend fun openFile(source: FileSource, name: String, mimeType: String?) {
    val type = mimeType ?: typeFromName(name)
    val uri = when (source) {
        is FileSource.LocalPath -> StoredFileProvider.uriFor(appContext(), File(source.path.toString()), name, type)
        is FileSource.ContentUri -> Uri.parse(source.uri)
    }
    DocumentRequests.start(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
    )
}

/** The save dialog creates the document; a copy that then fails deletes it, so no partial file is left behind. */
actual suspend fun saveFileCopy(source: FileSource, suggestedName: String, mimeType: String?): Boolean {
    val target = DocumentRequests.createDocument(suggestedName, mimeType ?: typeFromName(suggestedName)) ?: return false
    val resolver = appContext().contentResolver
    withContext(Dispatchers.IO) {
        try {
            resolver.openInput(source).use { input ->
                val output = resolver.openOutputStream(target, "w") ?: throw IOException("Cannot write $target")
                output.use { input.copyTo(it) }
            }
        } catch (e: Exception) {
            runGuarded { DocumentsContract.deleteDocument(resolver, target) }
            throw e
        }
    }
    return true
}

/**
 * The system document picker. Each pick's read permission is made persistable where the provider allows it, so a
 * file sent as a reference can still be read when someone fetches it later; Android keeps at most a few hundred such
 * grants per app and drops the oldest. A file whose grant cannot persist is copy-only.
 */
actual suspend fun pickFiles(): List<LocalFile> {
    val uris = DocumentRequests.openDocuments()
    val resolver = appContext().contentResolver
    return withContext(Dispatchers.IO) { uris.mapNotNull { resolver.localFile(it) } }
}

/** The system document picker offering the [PICKABLE_IMAGE_EXTENSIONS] types; the first image picked. */
actual suspend fun pickImage(): LocalFile? {
    val uri = DocumentRequests.openDocuments(PICKABLE_IMAGE_TYPES).firstOrNull() ?: return null
    val resolver = appContext().contentResolver
    return withContext(Dispatchers.IO) { resolver.localFile(uri) }
}

private val PICKABLE_IMAGE_TYPES = arrayOf("image/png", "image/jpeg", "image/gif", "image/webp")

@Composable
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onDrop: (List<LocalFile>) -> Unit): Modifier = this

/**
 * [uri] as a file to attach: its name, type and size as the provider reports them. The read permission is kept past
 * this activity where the provider allows it; otherwise the file is copy-only. Null when it cannot be read (gone, or
 * no permission). Blocking: call it off the main thread.
 */
internal fun ContentResolver.localFile(uri: Uri): LocalFile? {
    val persisted = try {
        takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (_: SecurityException) {
        // Granted only while the activity that received it lives (a share, most providers' picks).
        false
    }
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val (name, size) = try {
        query(uri, columns, null, null, null)?.use { row ->
            if (!row.moveToFirst()) return null
            val nameColumn = row.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeColumn = row.getColumnIndex(OpenableColumns.SIZE)
            Pair(
                row.takeIf { nameColumn >= 0 }?.getString(nameColumn),
                row.takeIf { sizeColumn >= 0 && !it.isNull(sizeColumn) }?.getLong(sizeColumn),
            )
        } ?: return null
    } catch (_: Exception) {
        return null
    }
    return LocalFile(
        name = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: FALLBACK_NAME,
        mimeType = getType(uri),
        // A provider that reports no size and streams through a pipe cannot be sent: the core refuses it by name.
        sizeBytes = size ?: descriptorSize(uri) ?: 0L,
        source = FileSource.ContentUri(uri.toString()),
        copyOnly = !persisted,
    )
}

private const val FALLBACK_NAME = "file"

private fun ContentResolver.descriptorSize(uri: Uri): Long? =
    runGuarded { openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { size -> size >= 0 } } }.getOrNull()

private fun ContentResolver.openInput(source: FileSource): InputStream = when (source) {
    is FileSource.LocalPath -> FileInputStream(source.path.toString())
    is FileSource.ContentUri -> openInputStream(Uri.parse(source.uri)) ?: throw IOException("Cannot read ${source.uri}")
}

private fun typeFromName(name: String): String =
    name.substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() }
        ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
        ?: "application/octet-stream"
