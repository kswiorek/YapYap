package org.yapyap.routing.presence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.message.buildSyncRoutingStack
import org.yapyap.routing.message.testDeviceIdentity
import org.yapyap.routing.router.FakeFrontierSnapshotProvider
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PresenceServiceTest {
    private val account = AccountId("presence-account")
    private val desktop = PeerId("presence-desktop")
    private val relay = PeerId("presence-relay")
    private val now = epochSeconds(10_000L)

    private val stack = buildSyncRoutingStack(
        localDevice = testDeviceIdentity(PeerId("presence-local-device")),
        peersByAccount = mapOf(account to listOf(desktop, relay)),
        relayDevices = setOf(relay),
        clock = FakeClock(now),
    )
    private val store = FakePeerAvailabilityStore()
    private val registry = PeerAvailabilityRegistry(stack.ctx.clock, MutableStateFlow(RouterConfig()), store)
    private val service = PresenceService(
        ctx = stack.ctx,
        lifecycle = RouterLifecycle(),
        peerAvailabilityRegistry = registry,
        peerAvailabilityStore = store,
        linkKeepers = emptyList(),
        pingProvider = PingProvider(
            stack.ctx, MutableStateFlow(RouterConfig()), FakeFrontierSnapshotProvider(), stack.systemSender, registry,
        ),
        syncing = flowOf(false),
        delivering = flowOf(false),
    )

    @Test
    fun account_withOnlyItsRelayOnline_isNotOnline() = runTest {
        registry.markReachable(relay, now)

        assertEquals(emptySet(), service.onlineAccounts.first())
        assertNull(service.accountReach(listOf(account)).getValue(account).lastSeen)
    }

    @Test
    fun account_withItsDesktopOnline_isOnlineUntilThatGoesOffline() = runTest {
        registry.markReachable(relay, now)
        registry.markReachable(desktop, now)
        assertEquals(setOf(account), service.onlineAccounts.first())

        registry.markOffline(desktop)
        assertEquals(emptySet(), service.onlineAccounts.first())
    }
}
