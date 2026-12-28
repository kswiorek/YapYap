package org.yapyap.wiring

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.writeString
import org.yapyap.config.ConfigValue
import org.yapyap.config.NetworkPolicyProblem
import org.yapyap.config.UpdateResult
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.testfixtures.FakeClock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class NetworkPolicyLoaderTest {
    private val dir = Path(SystemTemporaryDirectory, "yapyap-policy-${Uuid.random()}").also {
        SystemFileSystem.createDirectories(it)
    }
    private val userFile = Path(dir, "userSettings.toml")
    private val stateFile = Path(dir, "state.toml")

    @AfterTest
    fun cleanUp() {
        for (file in SystemFileSystem.list(dir)) SystemFileSystem.delete(file)
        SystemFileSystem.delete(dir)
    }

    /** Answers each url with its scripted body; an unscripted url fails. Records every fetch. */
    private class ScriptedFetcher : TorFetcher {
        val bodies = mutableMapOf<String, TorFetch>()
        val fetched = mutableListOf<String>()

        override suspend fun fetch(url: String, socksPort: Int, maxBytes: Int, timeout: kotlin.time.Duration): TorFetch {
            fetched += url
            return bodies[url] ?: TorFetch.Failed("no route")
        }
    }

    private class FakeTorAccess(online: Boolean = true) : TorAccess {
        override val online = MutableStateFlow(online)
        override suspend fun socksPort(): Int? = 9050
    }

    private class Harness(
        scope: TestScope,
        val store: ConfigStore,
        val tor: FakeTorAccess = FakeTorAccess(),
        val chain: MutableStateFlow<NetworkPolicySource> = MutableStateFlow(NetworkPolicySource.Default),
    ) {
        val fetcher = ScriptedFetcher()
        val loader = NetworkPolicyLoader(store.networkPolicyConfig, chain, store, tor, fetcher, FakeClock()).also {
            it.start(scope.backgroundScope)
        }
    }

    private fun store() = ConfigStore(userFile, stateFile, RuntimeConfig())

    private fun policy(vararg lines: String) = TorFetch.Body((listOf("schema = 1") + lines).joinToString("\n"))

    @Test
    fun accepted_policy_landsItsValues() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("pingInterval = \"10m\"", "maxRelays = 5")
        runCurrent()

        assertEquals(10.minutes, harness.store.routerConfig.value.pingInterval)
        assertEquals(5, harness.store.routerConfig.value.maxRelays)
        assertNull(harness.loader.status.value.problem)
        assertNotNull(harness.loader.status.value.lastAccepted)
    }

    @Test
    fun policy_breakingAnInvariant_isRejectedWhole() = runTest {
        val harness = Harness(this, store())
        // sweepInterval must stay longer than pingInterval (15m by default).
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5", "pingInterval = \"1h\"")
        runCurrent()

        assertEquals(RuntimeConfig().router.maxRelays, harness.store.routerConfig.value.maxRelays)
        assertIs<NetworkPolicyProblem.Rejected>(harness.loader.status.value.problem)
    }

    @Test
    fun policy_retryTimings_landTogether_whateverTheirOrder() = runTest {
        val harness = Harness(this, store())
        // Above the default cap of an hour, so it can land only with the longer cap that comes after it.
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy(
            "candidateRetryDelay = \"2h\"",
            "candidateMaxRetryDelay = \"4h\"",
            "pushWakeCallAttemptTimeout = \"3s\"",
            "ownDeviceGrace = \"20s\"",
            "initialReliability = 40",
        )
        runCurrent()

        val router = harness.store.routerConfig.value
        assertNull(harness.loader.status.value.problem)
        assertEquals(2.hours, router.candidateRetryDelay)
        assertEquals(4.hours, router.candidateMaxRetryDelay)
        assertEquals(3.seconds, router.pushWakeCallAttemptTimeout)
        assertEquals(20.seconds, router.ownDeviceGrace)
        assertEquals(0.4, router.initialReliability)
    }

    @Test
    fun policy_longerRingWithDeclinesKeptAsLong_isApplied() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] =
            policy("callRingWindow = \"2m\"", "ownDeviceDeclinesKept = \"2m\"")
        runCurrent()

        assertNull(harness.loader.status.value.problem)
        assertEquals(2.minutes, harness.store.orchestratorConfig.value.callRingWindow)
        assertEquals(2.minutes, harness.store.routerConfig.value.ownDeviceDeclinesKept)
    }

    @Test
    fun policy_declinesKeptForLessThanTheRing_isRejectedWhole() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("ownDeviceDeclinesKept = \"40s\"", "maxRelays = 5")
        runCurrent()

        assertEquals(RuntimeConfig().router.maxRelays, harness.store.routerConfig.value.maxRelays)
        assertIs<NetworkPolicyProblem.Rejected>(harness.loader.status.value.problem)
    }

    @Test
    fun policy_outOfBounds_isRejectedWhole() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("pingInterval = \"10m\"", "maxRelays = 0")
        runCurrent()

        assertEquals(RuntimeConfig().router.pingInterval, harness.store.routerConfig.value.pingInterval)
        assertIs<NetworkPolicyProblem.Rejected>(harness.loader.status.value.problem)
    }

    @Test
    fun policy_withAnUnknownSchema_isRejected() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = TorFetch.Body("schema = 2\nmaxRelays = 5")
        runCurrent()

        assertEquals(RuntimeConfig().router.maxRelays, harness.store.routerConfig.value.maxRelays)
        assertEquals(NetworkPolicyProblem.UnknownSchema(2), harness.loader.status.value.problem)
    }

    @Test
    fun policy_withAnUnreadableValue_isMalformed() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5", "pingInterval = \"soon\"")
        runCurrent()

        assertEquals(RuntimeConfig().router.maxRelays, harness.store.routerConfig.value.maxRelays)
        assertIs<NetworkPolicyProblem.Malformed>(harness.loader.status.value.problem)
    }

    @Test
    fun policy_unknownAndUserKeys_areIgnored() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] =
            policy("maxRelays = 5", "aFutureValue = 7", "relayForOthers = false")
        runCurrent()

        assertEquals(5, harness.store.routerConfig.value.maxRelays)
        assertEquals(RuntimeConfig().router.relayForOthers, harness.store.routerConfig.value.relayForOthers)
        assertNull(harness.loader.status.value.problem)
    }

    @Test
    fun fetchFailure_keepsThePolicy_andRetries() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5")
        runCurrent()
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = TorFetch.Failed("HTTP 429")

        advanceTimeBy(NetworkPolicyConfig().refreshInterval + 1.minutes)
        assertEquals(5, harness.store.routerConfig.value.maxRelays)
        assertEquals(NetworkPolicyProblem.FetchFailed("HTTP 429"), harness.loader.status.value.problem)

        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 6")
        advanceTimeBy(NetworkPolicyConfig().retryDelay + 1.minutes)
        assertEquals(6, harness.store.routerConfig.value.maxRelays)
    }

    @Test
    fun fetch_waitsForTor() = runTest {
        val harness = Harness(this, store(), FakeTorAccess(online = false))
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5")
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), harness.fetcher.fetched)

        harness.tor.online.value = true
        runCurrent()
        assertEquals(5, harness.store.routerConfig.value.maxRelays)
    }

    @Test
    fun cachedPolicy_isInForceAtTheNextStart() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5")
        runCurrent()

        assertEquals(5, store().routerConfig.value.maxRelays)
    }

    @Test
    fun networkPolicyUrl_replacesTheDefault_atOnce() = runTest {
        val harness = Harness(this, store())
        harness.fetcher.bodies["https://example.org/network.toml"] = policy("maxRelays = 7")
        runCurrent()

        val update = harness.store.updateUser("networkPolicyUrl", ConfigValue.Text("https://example.org/network.toml"))
        assertEquals(UpdateResult.Success, update)
        runCurrent()

        assertEquals("https://example.org/network.toml", harness.fetcher.fetched.last())
        assertEquals("https://example.org/network.toml", harness.loader.status.value.url)
        assertEquals(7, harness.store.routerConfig.value.maxRelays)
    }

    @Test
    fun networkValue_overridesTheUsers_andTheUsersReturnsWhenThePolicyDropsIt() = runTest {
        SystemFileSystem.sink(userFile).buffered().use {
            it.writeString(ConfigStore.tomlText(mapOf("maxRelays" to ConfigValue.Number(4))))
        }
        val harness = Harness(this, store())
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5")
        runCurrent()
        assertEquals(5, harness.store.routerConfig.value.maxRelays)

        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy()
        advanceTimeBy(NetworkPolicyConfig().refreshInterval + 1.minutes)
        assertEquals(4, harness.store.routerConfig.value.maxRelays)
    }

    @Test
    fun chainUrl_isFetched_andNothingBeforeTheChainIsFolded() = runTest {
        val harness = Harness(this, store(), chain = MutableStateFlow(NetworkPolicySource.Unfolded))
        harness.fetcher.bodies[DEFAULT_NETWORK_POLICY_URL] = policy("maxRelays = 5")
        harness.fetcher.bodies["https://fork.example/network.toml"] = policy("maxRelays = 6")
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), harness.fetcher.fetched)
        assertNull(harness.loader.status.value.url)

        harness.chain.value = NetworkPolicySource.Url("https://fork.example/network.toml")
        runCurrent()
        assertEquals(listOf("https://fork.example/network.toml"), harness.fetcher.fetched)
        assertEquals(6, harness.store.routerConfig.value.maxRelays)
    }

    @Test
    fun networkPolicyUrl_winsOverTheChains() = runTest {
        val harness = Harness(this, store(), chain = MutableStateFlow(NetworkPolicySource.Unfolded))
        harness.fetcher.bodies["https://mine.example/network.toml"] = policy("maxRelays = 7")
        harness.store.updateUser("networkPolicyUrl", ConfigValue.Text("https://mine.example/network.toml"))
        runCurrent()
        assertEquals(7, harness.store.routerConfig.value.maxRelays)

        harness.chain.value = NetworkPolicySource.Url("https://fork.example/network.toml")
        runCurrent()
        assertEquals(listOf("https://mine.example/network.toml"), harness.fetcher.fetched)
    }
}
