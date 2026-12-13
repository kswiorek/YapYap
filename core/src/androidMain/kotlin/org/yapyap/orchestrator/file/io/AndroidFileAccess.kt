package org.yapyap.orchestrator.file.io

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import org.yapyap.orchestrator.file.FileSource

/**
 * Android's [FileAccess]: paths through [paths], content URIs through [resolver]. A URI is opened as a file
 * descriptor, so positioned reads work on what providers back with a file (documents, media); a provider that
 * streams through a pipe reports no size, and reads from it fail with an [IOException].
 */
internal class AndroidFileAccess(
    private val resolver: ContentResolver,
    private val paths: FileAccess = NioFileAccess(),
) : FileAccess by paths {
    override suspend fun size(source: FileSource): Long? = when (source) {
        is FileSource.LocalPath -> paths.size(source)
        is FileSource.ContentUri -> withContext(Dispatchers.IO) {
            try {
                resolver.openFileDescriptor(Uri.parse(source.uri), "r")?.use { it.statSize.takeIf { size -> size >= 0 } }
            } catch (_: Exception) {
                // Gone, or the permission to read it was revoked.
                null
            }
        }
    }

    override suspend fun openReader(source: FileSource): PositionedHandle = when (source) {
        is FileSource.LocalPath -> paths.openReader(source)
        is FileSource.ContentUri -> withContext(Dispatchers.IO) {
            val descriptor = try {
                resolver.openFileDescriptor(Uri.parse(source.uri), "r")
            } catch (e: Exception) {
                throw IOException("Cannot open ${source.uri}", e)
            } ?: throw IOException("Cannot open ${source.uri}")
            // Closing the channel closes the stream, and the stream its descriptor.
            ChannelPositionedHandle(ParcelFileDescriptor.AutoCloseInputStream(descriptor).channel)
        }
    }
}
