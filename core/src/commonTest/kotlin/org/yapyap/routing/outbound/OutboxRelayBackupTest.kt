package org.yapyap.routing.outbound


import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.routing.policy.RelaySelectionPolicy
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RelayStatus
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.testEnvelope
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.RelayBackup
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.virtualClock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Relays back up a direct message only once the direct path looks doubtful — no link, no ACK
 * in time, or a retry — and at most once per message. While a link delivers, they carry nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboxRelayBackupTest {

    private val local = PeerId("backuplocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val peer = PeerId("backuppeerbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val peerTor = TorEndpoint("peer.onion", 80)
    private val relay = PeerId("backuprelaycccccccccccccccccccccccccccccccccccccccccccccccccccccc")
    private val relayTor = TorEndpoint("relay.onion", 80)
    private val otherRelay = PeerId("backuprelaydddddddddddddddddddddddddddddddddddddddddddddddddddddd")
    private val otherRelayTor = TorEndpoint("other-relay.onion", 80)
    private val now = epochSeconds(10_000)
    private val config = RouterConfig(retryLoopMaxIdlePoll = 60.seconds, relayBackupAfter = 30.seconds)

    private class StaticRelaySelection(var relays: List<PeerId>) : RelaySelectionPolicy {
        override suspend fun selectRelays(targetDevice: PeerId): List<PeerId> = relays
    }

    private val stores = mutableListOf<TestStores>()

    @AfterTest
    fun close() = stores.forEach { it.close() }

    private inner class Harness(
        val kernel: KernelHarness,
        val selection: StaticRelaySelection,
    ) {
        val tor get() = kernel.tor
        val outbox get() = kernel.outbox
        val processor get() = kernel.processor
        val clock get() = kernel.clock

        /** Relay copies made so far (copies target the relay; the direct targets the peer). */
        val backedUp: List<BinaryEnvelope> get() = outbox.enqueued.filter { it.target == relay }

        suspend fun enqueue(envelope: BinaryEnvelope, backup: RelayBackup = RelayBackup.PENDING) =
            processor.enqueueAndWake(
                envelope,
                clock.now(),
                relayBackup = backup,
                // Relay copies are keyed by the row's tag kind: an untagged row names nobody
                // waiting on its outcome, so it never owes a backup.
                tag = OutboxTag.Message(MessageId(Uuid.random())),
            )

        suspend fun backupOf(envelope: BinaryEnvelope): RelayBackup? = outbox.row(envelope.packetId)?.relayBackup
    }

    private fun TestScope.harness(
        linked: Boolean = true,
        relays: List<PeerId> = listOf(relay),
        relayLinked: Boolean = true,
    ): Harness {
        val selection = StaticRelaySelection(relays)
        val kernel = KernelHarness(
            identity = FakeIdentities(
                localDeviceId = local,
                devices = mapOf(AccountId("backup-account") to listOf(peer)),
                torEndpoints = mapOf(peer to peerTor, relay to relayTor, otherRelay to otherRelayTor),
            ),
            stores = TestStores().also { stores += it },
            clock = virtualClock(now),
            config = config,
            relaySelection = selection,
        )
        if (!linked) kernel.tor.unlinkedEndpoints += peerTor
        if (!relayLinked) kernel.tor.unlinkedEndpoints += relayTor
        kernel.processor.runIn(backgroundScope)
        runCurrent()
        return Harness(kernel, selection)
    }

    private fun message(type: PacketType = PacketType.MESSAGE) =
        testEnvelope(source = local, target = peer, type = type)

    @Test
    fun relayStatus_heldCopy_countsUntilItsTargetConfirms() = runTest {
        val h = harness(linked = false)
        val confirmed = message()
        val refused = message()
        for (copy in listOf(confirmed, refused)) {
            assertTrue(h.processor.enqueueRelayCopyAndWake(copy, h.clock.now(), budgetBytes = Long.MAX_VALUE))
        }
        h.enqueue(message())
        assertEquals(2, h.processor.relayStatus().heldMessages, "our own message is not relayed")

        h.processor.onDisposition(confirmed.packetId)
        h.processor.onDisposition(refused.packetId, PacketNackReason.DECLINED)

        assertEquals(RelayStatus(heldMessages = 0, heldBytes = 0, deliveredMessages = 1), h.processor.relayStatus())
    }

    @Test
    fun acknowledgedInTime_relaysCarryNothing() = runTest {
        val h = harness()
        val msg = message()
        h.enqueue(msg)
        runCurrent()
        assertEquals(1, h.tor.sends.size, "went straight over the link")

        h.processor.onDisposition(msg.packetId)
        advanceTimeBy(31.seconds)
        runCurrent()
        assertTrue(h.backedUp.isEmpty())
    }

    @Test
    fun notAcknowledgedInTime_isBackedUpOnce() = runTest {
        val h = harness()
        val msg = message()
        h.enqueue(msg)
        runCurrent()

        advanceTimeBy(29.seconds)
        runCurrent()
        assertTrue(h.backedUp.isEmpty(), "still within the ACK window")

        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(1, h.backedUp.size)
        assertContentEquals(msg.routingHeader, h.backedUp.single().routingHeader)
        assertContentEquals(msg.content, h.backedUp.single().content)
        assertEquals(RelayBackup.DEPOSITED, h.backupOf(msg))

        // The retry (the attempt went unacknowledged) finds the backup already made.
        h.processor.wake()
        advanceTimeBy(config.torRetryDelay)
        runCurrent()
        assertEquals(1, h.backedUp.size, "never twice")
    }

    @Test
    fun noLink_isBackedUpWhenItWaits() = runTest {
        val h = harness(linked = false)
        val msg = message()
        h.enqueue(msg)
        runCurrent()

        // No link to the peer: the direct copy waits, the relay copy goes (relay is linked).
        assertEquals(1, h.backedUp.size)
        assertEquals(1, h.tor.sends.size, "the relay copy goes while the direct waits")
        assertEquals(relay, h.tor.sends.single().second.target)
    }

    @Test
    fun retryAfterRestart_backsUpWithoutTheAckTimer() = runTest {
        // The in-memory ACK timer died with the process; the stored attempt count tells.
        val h = harness()
        val msg = message()
        h.outbox.enqueue(
            msg,
            h.clock.now(),
            relayBackup = RelayBackup.PENDING,
            tag = OutboxTag.Message(MessageId(Uuid.random())),
        )
        h.outbox.recordAttempt(msg.packetId, h.clock.now(), h.clock.now())
        h.processor.wake()
        runCurrent()

        assertEquals(1, h.backedUp.size)
    }

    @Test
    fun packetsWithoutABackup_neverGetOne() = runTest {
        val h = harness(linked = false)
        h.enqueue(message(), backup = RelayBackup.NONE)
        h.enqueue(message(PacketType.SYSTEM), backup = RelayBackup.NONE)
        runCurrent()
        advanceTimeBy(31.seconds)
        runCurrent()

        assertTrue(h.backedUp.isEmpty())
    }

    @Test
    fun noRelayToUse_backupStaysOwedUntilThereIsOne() = runTest {
        val h = harness(linked = false, relays = emptyList())
        val msg = message()
        h.enqueue(msg)
        runCurrent()
        assertEquals(RelayBackup.PENDING, h.backupOf(msg))

        h.selection.relays = listOf(relay)
        h.processor.onPeerOnline(peer)
        runCurrent()
        assertEquals(1, h.backedUp.size)
        assertEquals(RelayBackup.DEPOSITED, h.backupOf(msg))
    }

    @Test
    fun handOver_messageOnADeadLink_waitsUntilOneRelayConfirms() = runTest {
        val h = harness(relays = listOf(relay, otherRelay))
        h.enqueue(message())
        runCurrent()
        assertTrue(h.backedUp.isEmpty(), "the link took it")

        val handOver = launch { h.processor.handOverToRelays() }
        runCurrent()
        assertTrue(h.tor.sends.any { it.second.target == relay }, "the copy went out")
        assertTrue(handOver.isActive, "no relay has confirmed")

        h.processor.onDisposition(h.backedUp.single().packetId)
        runCurrent()
        assertTrue(handOver.isCompleted, "one relay is enough")
    }

    @Test
    fun handOver_copyRefused_waitsForTheOtherRelay() = runTest {
        val h = harness(relays = listOf(relay, otherRelay))
        h.enqueue(message())
        runCurrent()
        val handOver = launch { h.processor.handOverToRelays() }
        runCurrent()

        h.processor.onDisposition(h.backedUp.single().packetId, PacketNackReason.DECLINED)
        runCurrent()
        assertTrue(handOver.isActive)

        h.processor.onDisposition(h.outbox.enqueued.single { it.target == otherRelay }.packetId, PacketNackReason.DECLINED)
        runCurrent()
        assertTrue(handOver.isCompleted, "nobody is left to wait for")
    }

    @Test
    fun handOver_recipientConfirms_returns() = runTest {
        val h = harness()
        val msg = message()
        h.enqueue(msg)
        runCurrent()
        val handOver = launch { h.processor.handOverToRelays() }
        runCurrent()
        assertTrue(handOver.isActive)

        h.processor.onDisposition(msg.packetId)
        runCurrent()
        assertTrue(handOver.isCompleted)
    }

    @Test
    fun handOver_copyAlreadySentButUnconfirmed_waitsForIt() = runTest {
        val h = harness(linked = false)
        h.enqueue(message())
        runCurrent()
        assertEquals(1, h.backedUp.size, "copied at once: no link")

        val handOver = launch { h.processor.handOverToRelays() }
        runCurrent()
        assertTrue(handOver.isActive)

        h.processor.onDisposition(h.backedUp.single().packetId)
        runCurrent()
        assertTrue(handOver.isCompleted)
        assertEquals(1, h.backedUp.size, "never twice")
    }

    @Test
    fun handOver_nothingToWaitFor_returnsAtOnce() = runTest {
        val confirmed = harness()
        val msg = message()
        confirmed.enqueue(msg)
        runCurrent()
        confirmed.processor.onDisposition(msg.packetId)
        confirmed.processor.handOverToRelays()
        assertTrue(confirmed.backedUp.isEmpty())

        val relayAway = harness(relayLinked = false)
        relayAway.enqueue(message())
        runCurrent()
        relayAway.processor.handOverToRelays()
        assertEquals(1, relayAway.backedUp.size, "queued for the next start")
    }
}
