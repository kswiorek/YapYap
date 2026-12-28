package org.yapyap.routing.router

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.MapBackedCryptoSessionStore
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.e2ee.testCryptoLimits
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.DefaultSignatureProvider
import org.yapyap.crypto.store.BootstrapKeySource
import org.yapyap.protection.envelope.BootstrapProtection
import org.yapyap.protection.envelope.RatchetFileProtection
import org.yapyap.protection.envelope.RatchetMessageProtection
import org.yapyap.protection.envelope.RatchetSealer
import org.yapyap.protection.envelope.RatchetWebRtcSignalProtection
import org.yapyap.protection.envelope.SignedHopProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import kotlin.time.Clock

/** Stores for a [RouterHarness]: one thread of their own, as the router's threads share one database. */
internal fun routerStores(): TestStores = TestStores(dispatcher = Dispatchers.Default.limitedParallelism(1))

/** The app's own envelope protections over real ratchets, for the device [identity] stands for. */
internal fun ratchetProtections(
    identity: FakeIdentities,
    clock: Clock,
    crypto: CryptoProvider = DefaultCryptoProvider(),
    bootstrapKeys: BootstrapKeySource = BootstrapKeySource { null },
): EnvelopeProtections {
    val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
    val sessions = DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = MapBackedCryptoSessionStore(oneTimePreKeys),
        localIdentity = identity,
        localKeys = identity,
        peerKeys = identity,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore(),
        clock = clock,
        cryptoLimits = testCryptoLimits(),
        sessionConfig = MutableStateFlow(CryptoSessionConfig()),
        peerLocks = CryptoPeerLocks(),
    )
    val ratchet = RatchetSealer(sessions)
    return EnvelopeProtections(
        hop = SignedHopProtection(DefaultSignatureProvider(identity, identity, crypto), crypto),
        signal = RatchetWebRtcSignalProtection(ratchet),
        message = RatchetMessageProtection(ratchet),
        bootstrap = BootstrapProtection(crypto, bootstrapKeys),
        file = RatchetFileProtection(ratchet, crypto),
    )
}

/** One side of a [TwoRouterHarness]. */
internal class RouterNode(
    val account: AccountId,
    val peer: TestPeerIdentity,
    val harness: RouterHarness,
) {
    val deviceId: PeerId get() = peer.device.deviceId
    val router get() = harness.router
    val tor get() = harness.tor
}

/** Two routers that know each other's keys and endpoints; a test carries the packets between them. */
internal class TwoRouterHarness(
    val alice: RouterNode,
    val bob: RouterNode,
    private val stores: List<TestStores>,
) {
    suspend fun close() {
        alice.router.stop()
        bob.router.stop()
        stores.forEach { it.close() }
    }
}

internal suspend fun twoRouterHarness(
    clock: Clock = FakeClock(epochSeconds(10_000)),
    crypto: CryptoProvider = DefaultCryptoProvider(),
): TwoRouterHarness {
    val alice = buildTestPeerIdentity(crypto, "two-router-alice")
    val bob = buildTestPeerIdentity(crypto, "two-router-bob")
    val aliceAccount = AccountId("alice-account")
    val bobAccount = AccountId("bob-account")
    val aliceTor = TorEndpoint("alice.onion", 80)
    val bobTor = TorEndpoint("bob.onion", 80)
    val stores = listOf(routerStores(), routerStores())

    fun node(
        local: TestPeerIdentity,
        account: AccountId,
        endpoint: TorEndpoint,
        remote: TestPeerIdentity,
        remoteAccount: AccountId,
        remoteEndpoint: TorEndpoint,
        nodeStores: TestStores,
    ): RouterNode {
        val identity = FakeIdentities(
            localDeviceId = local.device.deviceId,
            localAccountId = account,
            devices = mapOf(remoteAccount to listOf(remote.device.deviceId)),
            local = local,
            peers = listOf(remote),
            torEndpoints = mapOf(remote.device.deviceId to remoteEndpoint),
            crypto = crypto,
        )
        val harness = RouterHarness(
            identity = identity,
            stores = nodeStores,
            tor = RecordingTorTransport(endpoint),
            clock = clock,
            protections = ratchetProtections(identity, clock, crypto),
        )
        return RouterNode(account, local, harness)
    }

    return TwoRouterHarness(
        alice = node(alice, aliceAccount, aliceTor, bob, bobAccount, bobTor, stores[0]),
        bob = node(bob, bobAccount, bobTor, alice, aliceAccount, aliceTor, stores[1]),
        stores = stores,
    )
}
