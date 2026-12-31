package org.yapyap.wiring

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.ReleaseAsset
import org.yapyap.config.UpdateCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private const val PLATFORM = "windows-x64"
private const val RELEASE_URL = "https://example.org/releases/v0.4.0"
private const val ASSET_URL = "https://example.org/YapYap-0.4.0.msi"
private val DIGEST = "ab".repeat(32)

class ReleaseFeedLoaderTest {
    private class FakeTorAccess(online: Boolean = true) : TorAccess {
        override val online = MutableStateFlow(online)
        override suspend fun socksPort(): Int? = 9050
    }

    /** Answers with [answer], counting the fetches. */
    private class ScriptedFetcher(var answer: TorFetch) : TorFetcher {
        var fetches = 0
        var lastUrl: String? = null

        override suspend fun fetch(url: String, socksPort: Int, maxBytes: Int, timeout: Duration): TorFetch {
            fetches++
            lastUrl = url
            return answer
        }
    }

    private fun feed(
        version: String = "0.4.0",
        schema: Int = 1,
        platform: String = PLATFORM,
        assetUrl: String = ASSET_URL,
        sha256: String = DIGEST,
    ): String =
        """{"schema":$schema,"version":"$version","url":"$RELEASE_URL","later":true,""" +
            """"assets":{"$platform":{"url":"$assetUrl","sha256":"$sha256","size":7}}}"""

    private fun TestScope.loader(
        fetcher: TorFetcher,
        tor: TorAccess = FakeTorAccess(),
        platform: String? = PLATFORM,
        config: StateFlow<ReleaseFeedConfig> = MutableStateFlow(ReleaseFeedConfig()),
    ) = ReleaseFeedLoader(config, "0.3.6", platform, tor, fetcher).also { it.start(backgroundScope) }

    private val update = AvailableUpdate("0.4.0", RELEASE_URL, ReleaseAsset(ASSET_URL, DIGEST))

    @Test
    fun newerRelease_isOffered() = runTest {
        val fetcher = ScriptedFetcher(TorFetch.Body(feed()))
        val loader = loader(fetcher)
        runCurrent()
        assertEquals(update, loader.update.value)
        assertEquals(RELEASE_FEED_URL, fetcher.lastUrl)
    }

    @Test
    fun betaVersions_switchedOnAndOff_readsTheOtherFeedAtOnce() = runTest {
        val config = MutableStateFlow(ReleaseFeedConfig())
        val fetcher = ScriptedFetcher(TorFetch.Body(feed("0.3.6")))
        val loader = loader(fetcher, config = config)
        runCurrent()

        fetcher.answer = TorFetch.Body(feed("0.4.0-beta2"))
        config.value = ReleaseFeedConfig(betaVersions = true)
        runCurrent()
        assertEquals(BETA_FEED_URL, fetcher.lastUrl)
        assertEquals("0.4.0-beta2", loader.update.value?.version)

        fetcher.answer = TorFetch.Failed("HTTP 503")
        config.value = ReleaseFeedConfig()
        runCurrent()
        assertEquals(RELEASE_FEED_URL, fetcher.lastUrl)
        assertNull(loader.update.value)
    }

    @Test
    fun sameOrOlderRelease_isNotOffered() {
        assertEquals(FeedParse.Parsed(null), parseReleaseFeed(feed("0.3.6"), "0.3.6", PLATFORM))
        assertEquals(FeedParse.Parsed(null), parseReleaseFeed(feed("0.2.9"), "0.3.6", PLATFORM))
    }

    @Test
    fun versions_compareAsNumbers() {
        assertEquals("0.10.0", offered("0.10.0", running = "0.9.9"))
        assertNull(offered("0.9.9", running = "0.10.0"))
    }

    @Test
    fun beta_isOfferedItsOwnRelease_andNoOlderOne() {
        assertEquals("0.4.0", offered("0.4.0", running = "0.4.0-beta2"))
        assertEquals("0.4.1", offered("0.4.1", running = "0.4.0-beta2"))
        assertNull(offered("0.3.9", running = "0.4.0-beta2"))
    }

    @Test
    fun beta_isOfferedToOlderVersionsOnly() {
        assertEquals("0.4.0-beta2", offered("0.4.0-beta2", running = "0.3.9"))
        assertEquals("0.4.0-beta2", offered("0.4.0-beta2", running = "0.4.0-beta"))
        assertEquals("0.4.0-beta10", offered("0.4.0-beta10", running = "0.4.0-beta9"))
        assertNull(offered("0.4.0-beta2", running = "0.4.0-beta2"))
        assertNull(offered("0.4.0-beta2", running = "0.4.0"))
        assertNull(offered("0.4.0-beta2", running = "0.4.0-beta2-nightly20261228"))
        assertEquals("0.4.0-beta3", offered("0.4.0-beta3", running = "0.4.0-beta2-nightly20261228"))
    }

    @Test
    fun nightly_isOfferedWhatComesAfterItsTag() {
        assertEquals("0.4.0", offered("0.4.0", running = "0.4.0-beta2-nightly20261228"))
        assertNull(offered("0.4.0", running = "0.4.0-nightly20261228"))
        assertEquals("0.4.1", offered("0.4.1", running = "0.4.0-nightly20261228"))
    }

    private fun offered(version: String, running: String): String? =
        assertIs<FeedParse.Parsed>(parseReleaseFeed(feed(version), running, PLATFORM)).update?.version

    @Test
    fun releaseWithoutThisPlatform_isNotOffered() {
        assertEquals(FeedParse.Parsed(null), parseReleaseFeed(feed(platform = "android"), "0.3.6", PLATFORM))
    }

    @Test
    fun unusableFeeds_areMalformed() {
        val unusable = listOf(
            "not json",
            "{}",
            feed(schema = 2),
            feed(version = "0.4"),
            feed(version = "0.4.0-rc1"),
            feed(assetUrl = "http://example.org/a.msi"),
            feed(sha256 = "ab"),
            feed(sha256 = "ZZ".repeat(32)),
        )
        for (text in unusable) assertIs<FeedParse.Malformed>(parseReleaseFeed(text, "0.3.6", PLATFORM), text)
    }

    @Test
    fun failedCheck_keepsTheUpdate_andRetriesSooner() = runTest {
        val fetcher = ScriptedFetcher(TorFetch.Body(feed()))
        val loader = loader(fetcher)
        runCurrent()
        fetcher.answer = TorFetch.Failed("HTTP 503")
        advanceTimeBy(ReleaseFeedConfig().checkInterval + 1.minutes)
        assertEquals(2, fetcher.fetches)
        assertEquals(update, loader.update.value)

        advanceTimeBy(ReleaseFeedConfig().retryDelay)
        assertEquals(3, fetcher.fetches)
    }

    @Test
    fun checkNow_readsOutOfTurn_andSaysWhatItFound() = runTest {
        val fetcher = ScriptedFetcher(TorFetch.Body(feed("0.3.6")))
        val loader = loader(fetcher)
        runCurrent()
        assertEquals(UpdateCheck.UP_TO_DATE, loader.checkNow())
        assertEquals(2, fetcher.fetches)

        fetcher.answer = TorFetch.Body(feed())
        assertEquals(UpdateCheck.NEWER_RELEASE, loader.checkNow())
        assertEquals(update, loader.update.value)

        fetcher.answer = TorFetch.Failed("HTTP 503")
        assertEquals(UpdateCheck.FAILED, loader.checkNow())
        assertEquals(update, loader.update.value)
    }

    @Test
    fun checkNow_offline_failsWithoutWaiting() = runTest {
        val fetcher = ScriptedFetcher(TorFetch.Body(feed()))
        assertEquals(UpdateCheck.FAILED, loader(fetcher, FakeTorAccess(online = false)).checkNow())
        assertEquals(0, fetcher.fetches)
    }

    @Test
    fun checkNow_answeredAfterSwitchingFeeds_changesNothing() = runTest {
        val config = MutableStateFlow(ReleaseFeedConfig(betaVersions = true))
        val answer = CompletableDeferred<TorFetch>()
        val fetcher = TorFetcher { url, _, _, _ -> if (url == BETA_FEED_URL) answer.await() else TorFetch.Body(feed("0.3.6")) }
        val loader = loader(fetcher, config = config)
        backgroundScope.launch { loader.checkNow() }
        runCurrent()
        config.value = ReleaseFeedConfig()
        runCurrent()

        answer.complete(TorFetch.Body(feed("0.4.0-beta2")))
        runCurrent()
        assertNull(loader.update.value)
    }

    @Test
    fun nothingIsFetched_beforeTorIsOnline_orWithoutReleases() = runTest {
        val tor = FakeTorAccess(online = false)
        val waiting = ScriptedFetcher(TorFetch.Body(feed()))
        val unreleased = ScriptedFetcher(TorFetch.Body(feed()))
        loader(waiting, tor)
        loader(unreleased, platform = null)
        runCurrent()
        assertEquals(0, waiting.fetches)
        assertEquals(0, unreleased.fetches)

        tor.online.value = true
        runCurrent()
        assertEquals(1, waiting.fetches)
    }
}
