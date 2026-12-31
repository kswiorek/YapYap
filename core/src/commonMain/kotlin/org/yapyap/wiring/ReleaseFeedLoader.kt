package org.yapyap.wiring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.UpdateCheck
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent

/**
 * Looks for a release newer than this build (docs/modules/updates.md §4.1): reads the feed through Tor once Tor is online,
 * then every [ReleaseFeedConfig.checkInterval], and after [ReleaseFeedConfig.retryDelay] when a try fails, which
 * leaves the last answer standing. A change of [ReleaseFeedConfig.betaVersions] drops the answer and reads at once, and
 * [checkNow] reads when the user asks. On a [platform] without releases it does nothing.
 */
internal class ReleaseFeedLoader(
    private val config: StateFlow<ReleaseFeedConfig>,
    private val runningVersion: String,
    private val platform: String?,
    private val tor: TorAccess,
    private val fetcher: TorFetcher,
) {
    private val _update = MutableStateFlow<AvailableUpdate?>(null)
    val update: StateFlow<AvailableUpdate?> = _update.asStateFlow()

    fun start(scope: CoroutineScope) {
        val platform = platform ?: return
        scope.launch {
            config.map(::feedUrl).distinctUntilChanged().collectLatest { url ->
                _update.value = null
                while (true) {
                    tor.online.first { it }
                    delay(if (check(url, platform)) config.value.checkInterval else config.value.retryDelay)
                }
            }
        }
    }

    /** Reads the feed once, out of turn. It fails at once while Tor is offline: somebody waits for the answer. */
    suspend fun checkNow(): UpdateCheck {
        if (platform == null || !tor.online.first() || !check(feedUrl(config.value), platform)) return UpdateCheck.FAILED
        return if (update.value != null) UpdateCheck.NEWER_RELEASE else UpdateCheck.UP_TO_DATE
    }

    private fun feedUrl(config: ReleaseFeedConfig): String = if (config.betaVersions) BETA_FEED_URL else RELEASE_FEED_URL

    /** One read of the feed at [url]: whether it worked. */
    private suspend fun check(url: String, platform: String): Boolean {
        val problem = read(url, platform) ?: return true
        AppLog.warn(
            component = LogComponent.CONFIG,
            event = LogEvent.RELEASE_FEED_NOT_READ,
            message = "Release feed not read",
            fields = mapOf("url" to url, "problem" to problem),
        )
        return false
    }

    /** Takes in the feed at [url]; null when it worked, else why not. */
    private suspend fun read(url: String, platform: String): String? {
        val socksPort = tor.socksPort() ?: return "Tor has no SOCKS listener"
        val current = config.value
        val text = when (val fetched = fetcher.fetch(url, socksPort, current.maxBytes, current.fetchTimeout)) {
            is TorFetch.Failed -> return fetched.reason
            is TorFetch.Body -> fetched.text
        }
        return when (val parsed = parseReleaseFeed(text, runningVersion, platform)) {
            is FeedParse.Malformed -> parsed.reason
            is FeedParse.Parsed -> {
                // The user may have switched to the other feed since.
                if (url == feedUrl(config.value)) _update.value = parsed.update
                null
            }
        }
    }
}
