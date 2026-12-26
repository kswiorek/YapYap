package org.yapyap.wiring

import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/** One fetch of a file: its text, or why there is none. */
internal sealed interface TorFetch {
    data class Body(val text: String) : TorFetch

    /** No usable answer: a connect or TLS failure, a timeout, an HTTP status other than 200, or a body over the limit. */
    data class Failed(val reason: String) : TorFetch
}

/** Tor as a [TorFetcher]'s callers see it. */
internal interface TorAccess {
    /** Whether Tor is bootstrapped and online now. */
    val online: Flow<Boolean>

    /** Tor's SOCKS listener port, read per fetch; null when it has none. */
    suspend fun socksPort(): Int?
}

/** Fetches a small text file over HTTPS through Tor's SOCKS listener on [socksPort], reading at most [maxBytes]. */
internal fun interface TorFetcher {
    suspend fun fetch(url: String, socksPort: Int, maxBytes: Int, timeout: Duration): TorFetch
}

/**
 * This platform's [TorFetcher] (guide §5: a choice with no runtime input, never swapped in production; tests hand
 * the loaders their own). The host name goes to Tor unresolved, so no lookup leaves the device in the clear.
 */
internal expect fun torFetcher(): TorFetcher

/** What every fetch calls itself: the systems' own names tell the device's model or its OS version. */
internal const val TOR_FETCH_USER_AGENT: String = "YapYap"

/** Where Tor's SOCKS listener is. */
internal const val TOR_SOCKS_HOST: String = "127.0.0.1"
