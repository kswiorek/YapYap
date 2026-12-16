package org.yapyap.gui.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.protocol.FileId

/**
 * Where the bytes of committed pictures are on this device, for pictures that do not belong to an account (a space's
 * icon and banner; account images go through [ProfileCache]). A file is read when a view first [request]s it and again
 * when the file changes, as a picture appears once its file is held.
 */
class ImageSourceCache(
    private val scope: CoroutineScope,
    private val files: FileTransferService,
) {
    private val _sources = MutableStateFlow<Map<FileId, FileSource>>(emptyMap())

    /** The sources of the files read so far; a file that is not held has no entry. */
    val sources: StateFlow<Map<FileId, FileSource>> = _sources.asStateFlow()
    private val requested = MutableStateFlow<Set<FileId>>(emptySet())

    /** Starts following file changes. */
    fun start() {
        scope.launch {
            files.fileChanges.collect { fileId -> if (fileId in requested.value) load(fileId) }
        }
    }

    /** Reads [fileId] once; later changes arrive through [start]'s collector. */
    fun request(fileId: FileId) {
        if (fileId in requested.getAndUpdate { it + fileId }) return
        scope.launch { load(fileId) }
    }

    private suspend fun load(fileId: FileId) {
        val source = (runGuarded { files.fileState(fileId) }.getOrNull() as? FileState.Available)?.source
        _sources.update { if (source == null) it - fileId else it + (fileId to source) }
    }
}

/** The shell's image source cache; null where there is no running core, so pictures fall back to their placeholders. */
val LocalImageSources = staticCompositionLocalOf<ImageSourceCache?> { null }

/** The local source of [image], requested on first use; null while the file is not held, without an image, or without a cache. */
@Composable
fun rememberImageSource(image: ProfileImage?): FileSource? {
    val cache = LocalImageSources.current ?: return null
    val fileId = image?.fileId ?: return null
    LaunchedEffect(cache, fileId) { cache.request(fileId) }
    val all: State<Map<FileId, FileSource>> = cache.sources.collectAsState()
    val source by remember(cache, fileId) { derivedStateOf { all.value[fileId] } }
    return source
}
