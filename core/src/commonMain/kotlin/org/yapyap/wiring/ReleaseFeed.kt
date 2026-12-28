package org.yapyap.wiring

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.ReleaseAsset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The release feed (docs/modules/updates.md §4.1). A build constant, never a setting or a network value: on Windows the app
 * runs the installer the feed names. A network that ships its own builds changes it in its own build.
 */
internal const val RELEASE_FEED_URL: String = "https://kswiorek.github.io/YapYap/release.json"

/** The feed format this build reads (`schema` in the file); any other is refused. */
private const val RELEASE_FEED_SCHEMA: Int = 1

private const val SHA256_HEX_LENGTH = 64

/** What a beta's version has after the release's (`1.2.3-beta4`; settings.gradle.kts checks the form). */
private const val BETA_SUFFIX = "-beta"

/** How the release feed is fetched. Internal: nothing a user or a network should tune. */
internal data class ReleaseFeedConfig(
    /** How often the feed is read again after a fetch that worked. */
    val checkInterval: Duration = 6.hours,
    /** Wait after a fetch that failed or a feed that does not read. */
    val retryDelay: Duration = 15.minutes,
    /** One fetch's whole budget over Tor. */
    val fetchTimeout: Duration = 2.minutes,
    /** The largest feed read. */
    val maxBytes: Int = 64 * 1024,
)

/** `release.json` as the Pages workflow writes it (tools/pages/build-site.sh); [assets] by [releasePlatform] name. */
@Serializable
private data class ReleaseFeedFile(
    val schema: Int,
    val version: String,
    val url: String,
    val assets: Map<String, Asset>,
) {
    @Serializable
    data class Asset(val url: String, val sha256: String)
}

/** A feed read as text: the update it offers, if any, or why it cannot be used. */
internal sealed interface FeedParse {
    /** [update] is null when the release is not newer than this build or has no file for this platform. */
    data class Parsed(val update: AvailableUpdate?) : FeedParse

    data class Malformed(val reason: String) : FeedParse
}

// Keys a newer feed adds are ignored; a change this build cannot read raises `schema`.
private val feedJson = Json { ignoreUnknownKeys = true }

/** Reads [text] for a build of [runningVersion] on [platform]. */
internal fun parseReleaseFeed(text: String, runningVersion: String, platform: String): FeedParse {
    val feed = try {
        feedJson.decodeFromString(ReleaseFeedFile.serializer(), text)
    } catch (e: IllegalArgumentException) {
        return FeedParse.Malformed(e.message ?: "not a release feed")
    }
    if (feed.schema != RELEASE_FEED_SCHEMA) return FeedParse.Malformed("schema ${feed.schema}")
    val released = versionNumbers(feed.version) ?: return FeedParse.Malformed("version '${feed.version}'")
    val running = versionNumbers(runningVersion.substringBefore('-'))
        ?: return FeedParse.Malformed("running version '$runningVersion'")
    // The feed names plain releases only; a beta comes before the release it is named for, a nightly after its tag.
    val order = compareVersions(released, running)
    val newer = order > 0 || order == 0 && BETA_SUFFIX in runningVersion
    if (!feed.url.startsWith("https://")) return FeedParse.Malformed("the release url is not https")
    val asset = feed.assets[platform]
    if (asset == null || !newer) return FeedParse.Parsed(null)
    if (!asset.url.startsWith("https://")) return FeedParse.Malformed("the $platform url is not https")
    if (asset.sha256.length != SHA256_HEX_LENGTH || asset.sha256.any { it !in '0'..'9' && it !in 'a'..'f' }) {
        return FeedParse.Malformed("the $platform sha256 is not a lowercase hex digest")
    }
    return FeedParse.Parsed(AvailableUpdate(feed.version, feed.url, ReleaseAsset(asset.url, asset.sha256)))
}

/** `major.minor.patch` as numbers; null when [version] is anything else. */
private fun versionNumbers(version: String): List<Int>? =
    version.split('.').map { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return null }.takeIf { it.size == 3 }

private fun compareVersions(a: List<Int>, b: List<Int>): Int =
    a.zip(b).firstOrNull { (x, y) -> x != y }?.let { (x, y) -> x.compareTo(y) } ?: 0

/** The name this platform's file has in the feed; null when releases have none for it. */
internal expect fun releasePlatform(): String?
