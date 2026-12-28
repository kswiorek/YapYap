package org.yapyap.routing.presence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.PingFrontiers
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.TestStores
import kotlin.test.AfterTest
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

    private val remoteDevice = PeerId("ping-remote-device")
    private val remoteAccount = AccountId("ping-remote-account")
    private val roomId = RoomId(Uuid.random())
    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private fun TestScope.harness() = PeerPacketHarness(
        this,
        stores,
        devices = mapOf(remoteAccount to listOf(remoteDevice)),
        torEndpoints = mapOf(remoteDevice to TorEndpoint("ping-remote.onion", 80)),
    )

    private fun replyPing(vararg rooms: Pair<RoomId, List<MessageId>>): SystemPayload.Ping =
        SystemPayload.Ping(
            pingId = Uuid.random(),
            isReply = true,
            selfReportedAvailability = 0.5,
            roomFrontiers = rooms.toList(),
        )

    /** What [provider] passes up, collected from now on. */
    private fun TestScope.frontiersOf(provider: PingProvider): List<PingFrontiers> {
        val received = mutableListOf<PingFrontiers>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { provider.frontiers.collect { received += it } }
        return received
    }

    @Test
    fun handlePing_reply_emitsResolvedSenderAccount() = runTest {
        val provider = harness().pingProvider()
        val received = frontiersOf(provider)
        val tip = MessageId(Uuid.random())

        provider.handlePing(remoteDevice, replyPing(roomId to listOf(tip)))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(PingFrontiers(remoteAccount, listOf(roomId to listOf(tip)))), received)
    }

    @Test
    fun handlePing_unknownDevice_emitsNullSenderButKeepsFrontiers() = runTest {
        // Known-room frontier sync doesn't need the sender — only the
        // unknown-room candidate path does (§6.2), so the ping is forwarded
        // with a null sender instead of being dropped.
        val provider = harness().pingProvider()
        val received = frontiersOf(provider)
        val tip = MessageId(Uuid.random())

        provider.handlePing(PeerId("ping-unknown-device"), replyPing(roomId to listOf(tip)))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(PingFrontiers(null, listOf(roomId to listOf(tip)))), received)
    }

    @Test
    fun probe_isAnsweredWithFrontiersForTheSendersAccount() = runTest {
        val h = harness()
        val askedFor = mutableListOf<AccountId>()
        val provider = h.pingProvider(
            frontiers = object : FrontierSnapshotProvider {
                override suspend fun latestRoomFrontiers(account: AccountId, role: DeviceRole): List<Pair<RoomId, List<MessageId>>> {
                    askedFor += account
                    return emptyList()
                }
            },
        )

        provider.handlePing(remoteDevice, replyPing().copy(isReply = false))

        assertEquals(listOf(remoteAccount), askedFor)
        assertEquals(1, h.tor.sends.size, "the probe is answered")
    }

    private fun sentPing(h: PeerPacketHarness): SystemPayload.Ping =
        SystemPayload.decode(h.tor.sends.single().second.routingHeader) as SystemPayload.Ping

    @Test
    fun ping_relayingForOthers_reportsOwnAvailability() = runTest {
        val h = harness()

        h.pingProvider().pingPeer(remoteDevice)

        assertTrue(sentPing(h).selfReportedAvailability > 0.0, "a fresh device reports its neutral score")
    }

    @Test
    fun ping_notRelayingForOthers_reportsZeroAvailability() = runTest {
        // Relay selection reads a reported 0 as opted out, so no peer deposits with us.
        val h = harness()

        h.pingProvider(config = MutableStateFlow(RouterConfig(relayForOthers = false))).pingPeer(remoteDevice)

        assertEquals(0.0, sentPing(h).selfReportedAvailability)
    }
}
