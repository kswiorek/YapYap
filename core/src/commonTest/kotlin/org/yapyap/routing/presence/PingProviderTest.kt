package org.yapyap.routing.presence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.message.SyncRoutingStack
import org.yapyap.routing.message.buildSyncRoutingStack
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.message.testDeviceIdentity
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.PingFrontiers
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Ping threading (docs/modules/room events.md §6): the sender account is resolved in
 * the routing layer and the flow stays account-level, both ways — frontiers
 * are asked for per account and received ones go up per account. What they
 * mean (sync, reopening declined syncs, removal re-push) is the orchestrator's
 * (DefaultSyncCoordinatorTest).
 */
class PingProviderTest {

    private val localDevice = PeerId("ping-local-device")
    private val remoteDevice = PeerId("ping-remote-device")
    private val remoteAccount = AccountId("ping-remote-account")
    private val roomId = RoomId(Uuid.random())
    private val now = epochSeconds(10_000L)

    private fun buildProvider(
        stack: SyncRoutingStack,
        frontiersAskedFor: MutableList<AccountId> = mutableListOf(),
        config: RouterConfig = RouterConfig(),
    ): PingProvider = PingProvider(
        ctx = stack.ctx,
        config = MutableStateFlow(config),
        frontierSnapshotProvider = object : FrontierSnapshotProvider {
            override suspend fun latestRoomFrontiers(account: AccountId, role: DeviceRole): List<Pair<RoomId, List<MessageId>>> {
                frontiersAskedFor += account
                return emptyList()
            }
        },
        systemSender = stack.systemSender,
        peerAvailabilityRegistry = PeerAvailabilityRegistry(
            stack.ctx.clock,
            MutableStateFlow(RouterConfig()),
            FakePeerAvailabilityStore(),
        ),
    )

    private fun replyPing(vararg rooms: Pair<RoomId, List<MessageId>>): SystemPayload.Ping =
        SystemPayload.Ping(
            pingId = Uuid.random(),
            isReply = true,
            selfReportedAvailability = 0.5,
            roomFrontiers = rooms.toList(),
        )

    private fun stack(): SyncRoutingStack =
        buildSyncRoutingStack(
            localDevice = testDeviceIdentity(localDevice),
            peersByAccount = mapOf(remoteAccount to listOf(remoteDevice)),
            torByPeer = mutableMapOf(remoteDevice to TorEndpoint("ping-remote.onion", 80)),
            clock = FakeClock(now),
        )

    @Test
    fun handlePing_reply_emitsResolvedSenderAccount() = runTest {
        val stack = stack()
        val provider = buildProvider(stack)
        val received = mutableListOf<PingFrontiers>()
        val collectJob = launch { provider.frontiers.collect { received.add(it) } }
        val tip = MessageId(Uuid.random())

        provider.handlePing(remoteDevice, replyPing(roomId to listOf(tip)))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(PingFrontiers(remoteAccount, listOf(roomId to listOf(tip)))), received)
        collectJob.cancel()
    }

    @Test
    fun handlePing_unknownDevice_emitsNullSenderButKeepsFrontiers() = runTest {
        // Known-room frontier sync doesn't need the sender — only the
        // unknown-room candidate path does (§6.2), so the ping is forwarded
        // with a null sender instead of being dropped.
        val stack = stack()
        val provider = buildProvider(stack)
        val received = mutableListOf<PingFrontiers>()
        val collectJob = launch { provider.frontiers.collect { received.add(it) } }
        val unknownDevice = PeerId("ping-unknown-device")
        val tip = MessageId(Uuid.random())

        provider.handlePing(unknownDevice, replyPing(roomId to listOf(tip)))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(PingFrontiers(null, listOf(roomId to listOf(tip)))), received)
        collectJob.cancel()
    }

    @Test
    fun probe_isAnsweredWithFrontiersForTheSendersAccount() = runTest {
        val stack = stack()
        val askedFor = mutableListOf<AccountId>()
        val provider = buildProvider(stack, askedFor)

        provider.handlePing(remoteDevice, replyPing().copy(isReply = false))

        assertEquals(listOf(remoteAccount), askedFor)
        assertEquals(1, stack.tor.sends.size, "the probe is answered")
    }

    private fun sentPing(stack: SyncRoutingStack): SystemPayload.Ping =
        SystemPayload.decode(stack.tor.sends.single().second.routingHeader) as SystemPayload.Ping

    @Test
    fun ping_relayingForOthers_reportsOwnAvailability() = runTest {
        val stack = stack()
        val provider = buildProvider(stack)

        provider.pingPeer(remoteDevice)

        assertTrue(sentPing(stack).selfReportedAvailability > 0.0, "a fresh device reports its neutral score")
    }

    @Test
    fun ping_notRelayingForOthers_reportsZeroAvailability() = runTest {
        // Relay selection reads a reported 0 as opted out, so no peer deposits with us.
        val stack = stack()
        val provider = buildProvider(stack, config = RouterConfig(relayForOthers = false))

        provider.pingPeer(remoteDevice)

        assertEquals(0.0, sentPing(stack).selfReportedAvailability)
    }
}
