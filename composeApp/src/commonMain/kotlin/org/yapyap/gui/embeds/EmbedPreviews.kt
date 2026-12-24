package org.yapyap.gui.embeds

import androidx.compose.runtime.staticCompositionLocalOf
import coil3.disk.DiskCache
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.yapyap.gui.identity.sha256Hex
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** What a link shows under a message (docs/modules/gui/11-files-and-embeds.md §6). */
@Serializable
sealed interface EmbedPreview {
    /** The link is an image; Coil loads and caches the bytes itself. */
    @Serializable
    data class Image(val url: String) : EmbedPreview

    /** The link is a page with usable metadata. */
    @Serializable
    data class Page(val page: PagePreview) : EmbedPreview

    /** Nothing to show (unsupported type, failure, offline): the plain link stays. */
    @Serializable
    data object None : EmbedPreview
}

/** The shell-wide link-preview source. */
val LocalEmbedPreviews = staticCompositionLocalOf<EmbedPreviews> { error("No embed previews provided") }

@Serializable
private data class Sidecar(val storedAtMillis: Long, val preview: EmbedPreview)

private const val MAX_HTML_BYTES = 512 * 1024
private const val RESOLVED_CACHE_SIZE = 256
private const val HEAD_END = "</head>"
private val failureRetryAfter = 1.hours
private val json = Json { ignoreUnknownKeys = true }

/**
 * Turns a link into an [EmbedPreview], reading the network once per URL: the result, a failure
 * included, is kept in a sidecar file under [cacheRoot]`/embed-meta` (docs/modules/gui/11-files-and-embeds.md
 * §2 keeps it apart from Coil's own folder). A failure is retried after one hour.
 */
class EmbedPreviews(
    private val http: HttpClient,
    cacheRoot: Path,
    private val clock: Clock = Clock.System,
) {
    private val metaDirectory = Path(cacheRoot, "embed-meta")

    /**
     * The previews read this session, newest last: a card composed again (a row scrolled back in) starts
     * from its preview instead of a skeleton that grows under the scroll. Touched only on the UI thread, by
     * composition ([cached]) and the cards' effects that call [preview].
     */
    private val resolved = LinkedHashMap<String, Sidecar>()

    /** [url]'s preview when this session already holds a current one; null when it must be read. */
    fun cached(url: String): EmbedPreview? = resolved[url]?.takeUnless(::isStale)?.preview

    private fun keepResolved(url: String, sidecar: Sidecar) {
        resolved.remove(url)
        resolved[url] = sidecar
        while (resolved.size > RESOLVED_CACHE_SIZE) resolved.remove(resolved.keys.first())
    }

    /** The preview of [url]: from its sidecar when one is current, else read from the web and stored. */
    suspend fun preview(url: String): EmbedPreview {
        cached(url)?.let { return it }
        val stored = readSidecar(sidecarPath(url))
        if (stored != null && !isStale(stored)) {
            keepResolved(url, stored)
            return stored.preview
        }
        val preview = try {
            readFromWeb(url)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            EmbedPreview.None
        }
        writeSidecar(url, preview)
        keepResolved(url, Sidecar(clock.now().toEpochMilliseconds(), preview))
        return preview
    }

    /** Deletes every stored preview; with Coil's disk cache cleared too, nothing of them remains. */
    suspend fun clear() {
        resolved.clear()
        clearStored()
    }

    private suspend fun clearStored() = withContext(Dispatchers.Default) {
        if (SystemFileSystem.exists(metaDirectory)) {
            SystemFileSystem.list(metaDirectory).forEach { SystemFileSystem.delete(it) }
        }
    }

    /**
     * Deletes the previews older than [retention], held in memory or stored, and the Coil entries of the images
     * they name from [imageCache], which has no age limit of its own (§6.5). An unreadable
     * sidecar is deleted too.
     */
    suspend fun sweep(retention: Duration, imageCache: DiskCache) {
        val oldest = clock.now() - retention
        resolved.values.removeAll { Instant.fromEpochMilliseconds(it.storedAtMillis) < oldest }
        sweepStored(oldest, imageCache)
    }

    private suspend fun sweepStored(oldest: Instant, imageCache: DiskCache) = withContext(Dispatchers.Default) {
        if (!SystemFileSystem.exists(metaDirectory)) return@withContext
        for (path in SystemFileSystem.list(metaDirectory)) {
            val sidecar = readSidecarBlocking(path)
            if (sidecar != null && Instant.fromEpochMilliseconds(sidecar.storedAtMillis) >= oldest) continue
            when (val preview = sidecar?.preview) {
                is EmbedPreview.Image -> imageCache.remove(preview.url)
                is EmbedPreview.Page -> preview.page.imageUrl?.let { imageCache.remove(it) }
                EmbedPreview.None, null -> Unit
            }
            SystemFileSystem.delete(path)
        }
    }

    private suspend fun readFromWeb(url: String): EmbedPreview =
        http.prepareGet(url).execute { response ->
            if (!response.status.isSuccess()) return@execute EmbedPreview.None
            val type = response.headers[HttpHeaders.ContentType].orEmpty().lowercase()
            when {
                type.startsWith("image/") -> EmbedPreview.Image(url)
                type.startsWith("text/html") -> {
                    val html = readHead(response.bodyAsChannel())
                    OgParser.parse(html, url)?.let { EmbedPreview.Page(it) } ?: EmbedPreview.None
                }

                else -> EmbedPreview.None
            }
        }

    /** Reads at most [MAX_HTML_BYTES] of [body], stopping once the head has ended; assumes UTF-8. */
    private suspend fun readHead(body: ByteReadChannel): String {
        val bytes = ByteArray(MAX_HTML_BYTES)
        var size = 0
        val chunk = ByteArray(8 * 1024)
        while (size < MAX_HTML_BYTES) {
            val read = body.readAvailable(chunk, 0, minOf(chunk.size, MAX_HTML_BYTES - size))
            if (read < 0) break
            chunk.copyInto(bytes, size, 0, read)
            val searchFrom = maxOf(0, size - HEAD_END.length)
            size += read
            if (bytes.decodeToString(searchFrom, size).contains(HEAD_END, ignoreCase = true)) break
        }
        return bytes.decodeToString(0, size)
    }

    /** A failure is retried after an hour; a page stored before [PagePreview.playerCard] existed is read again once. */
    private fun isStale(sidecar: Sidecar): Boolean = when (val preview = sidecar.preview) {
        EmbedPreview.None -> clock.now() - Instant.fromEpochMilliseconds(sidecar.storedAtMillis) >= failureRetryAfter
        is EmbedPreview.Page -> preview.page.playerCard == null
        is EmbedPreview.Image -> false
    }

    private fun sidecarPath(url: String) = Path(metaDirectory, sha256Hex(url) + ".json")

    private suspend fun readSidecar(path: Path): Sidecar? =
        withContext(Dispatchers.Default) { readSidecarBlocking(path) }

    private fun readSidecarBlocking(path: Path): Sidecar? {
        if (!SystemFileSystem.exists(path)) return null
        return try {
            json.decodeFromString<Sidecar>(SystemFileSystem.source(path).buffered().use { it.readString() })
        } catch (_: Exception) {
            null
        }
    }

    /** Written beside the target and moved into place, so a reader never sees half a file. */
    private suspend fun writeSidecar(url: String, preview: EmbedPreview) = withContext(Dispatchers.Default) {
        try {
            SystemFileSystem.createDirectories(metaDirectory)
            val target = sidecarPath(url)
            val temporary = Path(metaDirectory, target.name + ".tmp")
            val text = json.encodeToString(Sidecar(clock.now().toEpochMilliseconds(), preview))
            SystemFileSystem.sink(temporary).buffered().use { it.writeString(text) }
            SystemFileSystem.atomicMove(temporary, target)
        } catch (_: Exception) {
            // A cache that cannot be written only costs a repeat read.
        }
    }
}
