package org.yapyap.gui.media

import androidx.compose.runtime.staticCompositionLocalOf
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.disk.DiskCache
import coil3.map.Mapper
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.Options
import io.ktor.client.*
import kotlinx.io.files.Path
import okio.Path.Companion.toPath
import org.yapyap.orchestrator.file.FileSource

/** The loader every attachment and embed image goes through (docs/modules/gui/11-files-and-embeds.md §2). */
val LocalYapImageLoader = staticCompositionLocalOf<ImageLoader> { error("No image loader provided") }

/**
 * One loader for attachments and embeds, sharing the memory cache. Attachments are read from
 * their [FileSource] and never cached on disk again; web images go through [http] and Coil's disk
 * cache in [cacheDirectory], capped at [cacheMaxBytes] (it keys entries by SHA-256 of the URL).
 */
fun yapImageLoader(
    context: PlatformContext,
    http: HttpClient,
    cacheDirectory: Path,
    cacheMaxBytes: Long,
): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            add(FileSourceMapper)
            addPlatformDecoders()
            add(KtorNetworkFetcherFactory(httpClient = { http }))
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDirectory.toString().toPath())
                .maxSizeBytes(cacheMaxBytes)
                .build()
        }
        .build()

/** Hands Coil a [FileSource] as the path or URI its own file and content fetchers read. */
private object FileSourceMapper : Mapper<FileSource, Any> {
    override fun map(data: FileSource, options: Options): Any = when (data) {
        is FileSource.LocalPath -> data.path.toString().toPath()
        is FileSource.ContentUri -> data.uri
    }
}
