package org.yapyap.gui.embeds

import coil3.disk.DiskCache
import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.writeString
import okio.FileSystem
import okio.Path.Companion.toPath
import org.yapyap.gui.identity.sha256Hex
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

private class FakeClock(var current: Instant = Instant.fromEpochSeconds(1_700_000_000)) : Clock {
    override fun now(): Instant = current
}

/** Records which keys were removed; holds no entries. */
private class RecordingDiskCache : DiskCache {
    val removed = mutableListOf<String>()
    override val size: Long = 0
    override val maxSize: Long = 0
    override val directory: okio.Path = "/".toPath()
    override val fileSystem: FileSystem get() = error("RecordingDiskCache holds no files")
    override fun openSnapshot(key: String): DiskCache.Snapshot? = null
    override fun openEditor(key: String): DiskCache.Editor? = null
    override fun remove(key: String): Boolean = removed.add(key)
    override fun clear() = Unit
    override fun shutdown() = Unit
}

class EmbedPreviewsTest {
    private val root = Path(SystemTemporaryDirectory, "embed-previews-" + Uuid.random())
    private val clock = FakeClock()
    private val requests = mutableListOf<HttpRequestData>()

    @AfterTest
    fun deleteRoot() {
        if (SystemFileSystem.exists(root)) {
            SystemFileSystem.list(Path(root, "embed-meta")).forEach { SystemFileSystem.delete(it) }
            SystemFileSystem.delete(Path(root, "embed-meta"))
            SystemFileSystem.delete(root)
        }
    }

    private fun previews(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        EmbedPreviews(embedHttpClient(MockEngine { request -> requests += request; handler(request) }), root, clock)

    private val html = headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8")

    @Test
    fun preview_imageContentType_returnsImageWithoutParsing() = runTest {
        val previews =
            previews { respond("not parsed", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png")) }
        assertEquals(EmbedPreview.Image("https://a.example/x.png"), previews.preview("https://a.example/x.png"))
    }

    @Test
    fun cached_afterPreview_holdsItUntilCleared() = runTest {
        val previews = previews { respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png")) }
        val url = "https://a.example/x.png"
        assertEquals(null, previews.cached(url))

        previews.preview(url)
        assertEquals(EmbedPreview.Image(url), previews.cached(url))

        previews.clear()
        assertEquals(null, previews.cached(url))
    }

    @Test
    fun sweep_oldPreview_leavesTheSessionCache() = runTest {
        val previews = previews { respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png")) }
        previews.preview("https://a.example/old.png")
        clock.current += 40.days

        previews.sweep(30.days, RecordingDiskCache())

        assertEquals(null, previews.cached("https://a.example/old.png"))
    }

    @Test
    fun preview_htmlWithOg_returnsPage() = runTest {
        val previews =
            previews { respond("<head><meta property=\"og:title\" content=\"Hi\"></head>", HttpStatusCode.OK, html) }
        val result = previews.preview("https://a.example/p")
        assertEquals(
            EmbedPreview.Page(
                PagePreview(
                    "https://a.example/p",
                    null,
                    "Hi",
                    null,
                    null,
                    null,
                    playerCard = false
                )
            ), result
        )
    }

    @Test
    fun preview_unknownContentType_returnsNone() = runTest {
        val previews =
            previews { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        assertEquals(EmbedPreview.None, previews.preview("https://a.example/data"))
    }

    @Test
    fun preview_serverError_returnsNone() = runTest {
        val previews = previews { respond("", HttpStatusCode.InternalServerError, html) }
        assertEquals(EmbedPreview.None, previews.preview("https://a.example/p"))
    }

    @Test
    fun preview_threeRedirects_isFollowed() = runTest {
        val previews = previews { request ->
            val hop = request.url.encodedPath.removePrefix("/r").toIntOrNull()
            if (hop == null || hop >= 3) respond("<title>End</title>", HttpStatusCode.OK, html)
            else respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/r${hop + 1}"))
        }
        val result = previews.preview("https://a.example/r0")
        assertEquals("End", (result as EmbedPreview.Page).page.title)
    }

    @Test
    fun preview_fourRedirects_returnsNone() = runTest {
        val previews = previews { request ->
            val hop = request.url.encodedPath.removePrefix("/r").toInt()
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/r${hop + 1}"))
        }
        assertEquals(EmbedPreview.None, previews.preview("https://a.example/r0"))
        assertEquals(4, requests.size)
    }

    @Test
    fun preview_redirectToFtp_returnsNoneWithoutRequestingIt() = runTest {
        val previews = previews {
            respond(
                "",
                HttpStatusCode.MovedPermanently,
                headersOf(HttpHeaders.Location, "ftp://a.example/file")
            )
        }
        assertEquals(EmbedPreview.None, previews.preview("https://a.example/p"))
        assertEquals(1, requests.size)
    }

    @Test
    fun preview_nonWebScheme_returnsNoneWithoutRequest() = runTest {
        val previews = previews { respond("x", HttpStatusCode.OK, html) }
        assertEquals(EmbedPreview.None, previews.preview("ftp://a.example/file"))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun preview_imageOverTenMegabytes_returnsNone() = runTest {
        val previews = previews {
            respond(
                "",
                HttpStatusCode.OK,
                headersOf(
                    HttpHeaders.ContentType to listOf("image/png"),
                    HttpHeaders.ContentLength to listOf("20000000")
                )
            )
        }
        assertEquals(EmbedPreview.None, previews.preview("https://a.example/big.png"))
    }

    @Test
    fun preview_secondCall_usesSidecar() = runTest {
        val previews = previews { respond("<title>T</title>", HttpStatusCode.OK, html) }
        val first = previews.preview("https://a.example/p")
        val second = previews.preview("https://a.example/p")
        assertEquals(first, second)
        assertEquals(1, requests.size)
    }

    @Test
    fun preview_failure_notRequestedAgainWithinAnHour() = runTest {
        val previews = previews { respond("", HttpStatusCode.NotFound, html) }
        previews.preview("https://a.example/p")
        clock.current += 59.minutes
        previews.preview("https://a.example/p")
        assertEquals(1, requests.size)
    }

    @Test
    fun preview_failure_requestedAgainAfterAnHour() = runTest {
        var ok = false
        val previews = previews {
            if (ok) respond("<title>Back</title>", HttpStatusCode.OK, html) else respond(
                "",
                HttpStatusCode.NotFound,
                html
            )
        }
        previews.preview("https://a.example/p")
        clock.current += 61.minutes
        ok = true
        val result = previews.preview("https://a.example/p")
        assertEquals(2, requests.size)
        assertEquals("Back", (result as EmbedPreview.Page).page.title)
    }

    @Test
    fun preview_twoMegabyteBody_stillParsesHead() = runTest {
        val body = "<head><title>Big</title></head><body>" + "x".repeat(2 * 1024 * 1024) + "</body>"
        val previews = previews { respond(body, HttpStatusCode.OK, html) }
        assertEquals("Big", (previews.preview("https://a.example/p") as EmbedPreview.Page).page.title)
    }

    @Test
    fun preview_twoMegabyteBodyWithoutHeadEnd_readsOnlyTheCap() = runTest {
        val body =
            "<title>Early</title>" + "x".repeat(2 * 1024 * 1024) + "<meta property=\"og:description\" content=\"late\">"
        val previews = previews { respond(body, HttpStatusCode.OK, html) }
        val page = (previews.preview("https://a.example/p") as EmbedPreview.Page).page
        assertEquals("Early", page.title)
        assertEquals(null, page.description)
    }

    @Test
    fun preview_storedPageWithoutPlayerCard_isReadAgain() = runTest {
        val previews = previews { respond("<title>T</title>", HttpStatusCode.OK, html) }
        val sidecar = Path(root, "embed-meta", sha256Hex("https://a.example/p") + ".json")
        SystemFileSystem.createDirectories(Path(root, "embed-meta"))
        val old = """{"storedAtMillis":${
            clock.now().toEpochMilliseconds()
        },"preview":{"type":"org.yapyap.gui.embeds.EmbedPreview.Page","page":{"url":"https://a.example/p","siteName":null,"title":"Old","description":null,"imageUrl":null,"imageWidth":null}}}"""
        SystemFileSystem.sink(sidecar).buffered().use { it.writeString(old) }

        val result = previews.preview("https://a.example/p")

        assertEquals(1, requests.size)
        assertEquals(false, (result as EmbedPreview.Page).page.playerCard)
        previews.preview("https://a.example/p")
        assertEquals(1, requests.size)
    }

    @Test
    fun clear_removesStoredPreviews() = runTest {
        val previews = previews { respond("<title>T</title>", HttpStatusCode.OK, html) }
        previews.preview("https://a.example/p")
        previews.clear()
        previews.preview("https://a.example/p")
        assertEquals(2, requests.size)
    }

    @Test
    fun sweep_oldSidecarDeleted_freshKept() = runTest {
        val previews = previews { respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png")) }
        previews.preview("https://a.example/old.png")
        clock.current += 40.days
        previews.preview("https://a.example/fresh.png")
        val cache = RecordingDiskCache()

        previews.sweep(30.days, cache)

        assertEquals(listOf("https://a.example/old.png"), cache.removed)
        requests.clear()
        previews.preview("https://a.example/fresh.png")
        assertTrue(requests.isEmpty())
        previews.preview("https://a.example/old.png")
        assertEquals(1, requests.size)
    }

    @Test
    fun sweep_oldPageSidecar_removesItsThumbnailFromImageCache() = runTest {
        val previews = previews {
            respond(
                "<head><meta property=\"og:image\" content=\"https://c.example/t.png\"></head>",
                HttpStatusCode.OK,
                html
            )
        }
        previews.preview("https://a.example/p")
        clock.current += 2.hours
        val cache = RecordingDiskCache()

        previews.sweep(1.hours, cache)

        assertEquals(listOf("https://c.example/t.png"), cache.removed)
    }

    @Test
    fun sweep_noMetaDirectory_doesNothing() = runTest {
        val cache = RecordingDiskCache()
        previews { respond("", HttpStatusCode.OK, html) }.sweep(1.days, cache)
        assertFalse(SystemFileSystem.exists(root))
    }
}
