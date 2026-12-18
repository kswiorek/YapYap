package org.yapyap.gui.platform

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import java.io.File
import java.io.InputStream

/** Opens [source] as a read-only descriptor: a stored file directly, a picked document through its content URI. */
internal fun ContentResolver.openDescriptor(source: FileSource): ParcelFileDescriptor = when (source) {
    is FileSource.LocalPath -> ParcelFileDescriptor.open(File(source.path.toString()), ParcelFileDescriptor.MODE_READ_ONLY)
    is FileSource.ContentUri -> checkNotNull(openFileDescriptor(Uri.parse(source.uri), "r")) { "Cannot open ${source.uri}" }
}

/** Opens [source]'s bytes; closing the stream closes its descriptor. */
internal fun ContentResolver.openInput(source: FileSource): InputStream =
    ParcelFileDescriptor.AutoCloseInputStream(openDescriptor(source))

/** The size a provider reports for [uri], or null when it does not or cannot open it. */
internal fun ContentResolver.descriptorSize(uri: Uri): Long? =
    runGuarded { openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { size -> size >= 0 } } }.getOrNull()

/** [source] as a URI the viewing app can read: a stored file lent through [StoredFileProvider], or the picked one. */
internal fun fileUri(context: Context, source: FileSource, name: String, mimeType: String): Uri = when (source) {
    is FileSource.LocalPath -> StoredFileProvider.uriFor(context, File(source.path.toString()), name, mimeType)
    is FileSource.ContentUri -> Uri.parse(source.uri)
}
