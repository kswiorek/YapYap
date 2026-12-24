package org.yapyap.wiring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.config.NetworkPolicyProblem
import org.yapyap.config.NetworkPolicyStatus
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import kotlin.time.Clock

/** Where the loader hands an accepted policy: [ConfigStore], which checks it whole before it lands. */
internal fun interface NetworkPolicySink {
    suspend fun applyNetwork(network: Overrides): PolicyApplication
}

/**
 * Keeps this device on its network's policy file (docs/modules/updates.md §2.3): fetches it through Tor once Tor is online,
 * then every [NetworkPolicyConfig.refreshInterval], at once when the url changes, and after
 * [NetworkPolicyConfig.retryDelay] when a try lands nothing. A failure never touches the policy in force.
 *
 * The url is the user's `networkPolicyUrl` when set, otherwise [chain]'s, otherwise the upstream default (§2.2).
 * Without a user url nothing is fetched until the chain is folded, so a forked network's device never takes the
 * upstream file at start.
 */
internal class NetworkPolicyLoader(
    private val config: StateFlow<NetworkPolicyConfig>,
    private val chain: StateFlow<NetworkPolicySource>,
    private val sink: NetworkPolicySink,
    private val tor: TorAccess,
    private val fetcher: TorFetcher,
    private val clock: Clock,
) {
    private val _status = MutableStateFlow(NetworkPolicyStatus(urlOf(config.value.url, chain.value), null, null))
    val status: StateFlow<NetworkPolicyStatus> = _status.asStateFlow()

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(config.map { it.url }, chain, ::urlOf).distinctUntilChanged().collectLatest { url ->
                _status.value = NetworkPolicyStatus(url, lastAccepted = null, problem = null)
                if (url == null) return@collectLatest
                while (true) {
                    tor.online.first { it }
                    val landed = fetchOnce(url)
                    delay(if (landed) config.value.refreshInterval else config.value.retryDelay)
                }
            }
        }
    }

    /** The url to fetch from the user's setting and the chain's; null while only the unfolded chain could name it. */
    private fun urlOf(userUrl: String, chain: NetworkPolicySource): String? = userUrl.ifEmpty { null } ?: when (chain) {
        NetworkPolicySource.Unfolded -> null
        NetworkPolicySource.Default -> DEFAULT_NETWORK_POLICY_URL
        is NetworkPolicySource.Url -> chain.url
    }

    /** One try at [url]; true when a policy landed. */
    private suspend fun fetchOnce(url: String): Boolean {
        val problem = problemOf(url)
        _status.value = if (problem == null) {
            NetworkPolicyStatus(url, lastAccepted = clock.now(), problem = null)
        } else {
            AppLog.warn(
                component = LogComponent.CONFIG,
                event = LogEvent.NETWORK_POLICY_NOT_APPLIED,
                message = "Network policy not applied",
                fields = mapOf("url" to url, "problem" to problem),
            )
            _status.value.copy(problem = problem)
        }
        return problem == null
    }

    private suspend fun problemOf(url: String): NetworkPolicyProblem? {
        val socksPort = tor.socksPort() ?: return NetworkPolicyProblem.FetchFailed("Tor has no SOCKS listener")
        val current = config.value
        val text = when (val fetched = fetcher.fetch(url, socksPort, current.maxBytes, current.fetchTimeout)) {
            is TorFetch.Failed -> return NetworkPolicyProblem.FetchFailed(fetched.reason)
            is TorFetch.Body -> fetched.text
        }
        val overrides = when (val parsed = parseNetworkPolicy(text)) {
            is PolicyParse.UnknownSchema -> return NetworkPolicyProblem.UnknownSchema(parsed.schema)
            is PolicyParse.Malformed -> return NetworkPolicyProblem.Malformed(parsed.reason)
            is PolicyParse.Parsed -> parsed.overrides
        }
        return when (val applied = sink.applyNetwork(overrides)) {
            PolicyApplication.Applied -> {
                // Which values the file had when it was read: a page just published can still serve its old copy.
                AppLog.info(
                    component = LogComponent.CONFIG,
                    event = LogEvent.NETWORK_POLICY_APPLIED,
                    message = "Network policy applied",
                    fields = mapOf("url" to url, "values" to overrides),
                )
                null
            }
            is PolicyApplication.Rejected -> NetworkPolicyProblem.Rejected(applied.reasons)
        }
    }
}
