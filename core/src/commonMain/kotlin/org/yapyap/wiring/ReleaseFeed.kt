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

/** The same for whoever wants betas: it names the newest beta, or the release once that is newer. */
internal const val BETA_FEED_URL: String = "https://kswiorek.github.io/YapYap/release-beta.json"

/** The feed format this build reads (`schema` in the file); any other is refused. */
private const val RELEASE_FEED_SCHEMA: Int = 1

private const val SHA256_HEX_LENGTH = 64

/** A version as settings.gradle.kts checks it, without a nightly's date; `1.2.3-beta` is beta 1. */
private val VERSION = Regex("""(\d+)\.(\d+)\.(\d+)(-beta(\d*))?""")

/** Which releases are offered and how the feed is fetched; only [betaVersions] is a setting. */
internal data class ReleaseFeedConfig(
    /** Offers betas too ([BETA_FEED_URL]). */
    val betaVersions: Boolean = false,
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
    val released = versionRank(feed.version) ?: return FeedParse.Malformed("version '${feed.version}'")
    // A nightly comes after the tag it is named for and before the next one.
    val running = versionRank(runningVersion.substringBefore("-nightly"))
        ?: return FeedParse.Malformed("running version '$runningVersion'")
    val newer = compareRanks(released, running) > 0
    if (!feed.url.startsWith("https://")) return FeedParse.Malformed("the release url is not https")
    val asset = feed.assets[platform]
    if (asset == null || !newer) return FeedParse.Parsed(null)
    if (!asset.url.startsWith("https://")) return FeedParse.Malformed("the $platform url is not https")
    if (asset.sha256.length != SHA256_HEX_LENGTH || asset.sha256.any { it !in '0'..'9' && it !in 'a'..'f' }) {
        return FeedParse.Malformed("the $platform sha256 is not a lowercase hex digest")
    }
    return FeedParse.Parsed(AvailableUpdate(feed.version, feed.url, ReleaseAsset(asset.url, asset.sha256)))
}

/** Major, minor, patch and beta as numbers, a release ranking after its betas; null when [version] is no version. */
private fun versionRank(version: String): List<Int>? {
    val (major, minor, patch, suffix, beta) = VERSION.matchEntire(version)?.destructured ?: return null
    val stage = if (suffix.isEmpty()) "${Int.MAX_VALUE}" else beta.ifEmpty { "1" }
    return listOf(major, minor, patch, stage).map { it.toIntOrNull() ?: return null }
}

private fun compareRanks(a: List<Int>, b: List<Int>): Int =
    a.zip(b).firstOrNull { (x, y) -> x != y }?.let { (x, y) -> x.compareTo(y) } ?: 0

/** The name this platform's file has in the feed; null when releases have none for it. */
internal expect fun releasePlatform(): String?
