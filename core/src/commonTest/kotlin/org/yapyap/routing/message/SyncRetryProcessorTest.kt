package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.SyncAttempt
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase

class SyncRetryProcessorTest {

    private val localDevice = PeerId("retry-local-device")
    private val remoteDevice = PeerId("retry-remote-device")
    private val otherDevice = PeerId("retry-other-device")
    private val remoteAccount = AccountId("retry-remote-account")
    private val roomId = RoomId(Uuid.random())
    private val now = epochSeconds(10_000L)

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private inner class Harness(
        val scope: TestScope,
        val kernel: KernelHarness,
        val pending: FakePendingSyncRepository,
        val processor: MessagePullProcessor,
    ) {
        val outbox get() = kernel.outbox

        /** One run of the loop: what is due now is dealt with, then it is stopped. */
        fun runOnce() {
            val job = processor.runIn(scope.backgroundScope)
            scope.runCurrent()
            job.cancel()
            scope.runCurrent()
        }

        suspend fun pendingSync(firstAttemptAt: Instant = now): SyncId {
            val syncId = SyncId(Uuid.random())
            pending.insertSync(
                syncId,
                roomId,
                targetMessageId = MessageId(Uuid.random()),
                candidateAccounts = listOf(remoteAccount)
            )
            processor.start(syncId, firstAttemptAt)
            return syncId
        }
    }

    /** The row of [syncId] in the real store, whenever it is due; null once dropped. */
    private suspend fun attemptOf(syncId: SyncId): SyncAttempt? =
        stores.syncAttempts.findDue(now + 3_650.days, limit = 100).firstOrNull { it.syncId == syncId }

    private suspend fun attemptsOf(syncId: SyncId): Int = assertNotNull(attemptOf(syncId)).attempts

    /** When the only tracked sync is next due. */
    private suspend fun nextAttemptAt(): Instant? = stores.syncAttempts.earliestDueAt()

    private suspend fun declinedDevices(syncId: SyncId) = stores.syncAttempts.declinedDevices(syncId)

    /** [policy] null: the real one, with every device in [devices] Tor-linked unless in [unlinked]. */
    private fun TestScope.harness(
        policy: SyncPeerPolicy? = null,
        devices: List<PeerId> = listOf(remoteDevice),
        unlinked: Set<PeerId> = emptySet(),
    ): Harness {
        val kernel = KernelHarness(
            FakeIdentities(
                localDevice,
                devices = mapOf(remoteAccount to devices),
                torEndpoints = devices.associateWith { endpointOf(it) },
            ),
            stores,
            clock = FakeClock(now),
        )
        kernel.tor.unlinkedEndpoints += unlinked.map { endpointOf(it) }
        val pending = FakePendingSyncRepository()
        val processor = kernel.pullProcessor(
            syncs = RecordingSyncPayloadProvider(pending = pending),
            peerPolicy = policy ?: DefaultSyncPeerPolicy(kernel.ctx),
        )
        return Harness(this, kernel, pending, processor)
    }

    private fun endpointOf(device: PeerId) = TorEndpoint("${device.id}.onion", 80)

    @Test
    fun dueSync_queuesOneTaggedRequestInTheOutbox() = runTest {
        val h = harness(FixedSyncPeerPolicy(nextDevice = remoteDevice))
        val syncId = h.pendingSync()

        h.runOnce()

        val queued = h.outbox.enqueued.single()
        assertEquals(remoteDevice, queued.target)
        assertEquals(PacketType.MESSAGE, queued.packetType)
        assertTrue(queued.dispositionRequested, "the answer (ACK or NACK) is what moves the sync on")
        assertEquals(OutboxTag.Sync(syncId), h.outbox.row(queued.packetId)?.tag)
        assertEquals(1, attemptsOf(syncId))
    }

    @Test
    fun attemptStillInOutbox_isNotAskedAgain() = runTest {
        val h = harness(FixedSyncPeerPolicy(nextDevice = remoteDevice))
        val syncId = h.pendingSync()
        h.runOnce()
        stores.syncAttempts.advanceToNow(listOf(syncId), now)

        h.runOnce()

        assertEquals(1, h.outbox.enqueued.size)
        assertEquals(1, attemptsOf(syncId), "waiting on an attempt doesn't count as one")
        assertEquals(now + 60.seconds, nextAttemptAt())
    }

    @Test
    fun satisfiedSync_isDroppedWithoutAsking() = runTest {
        val h = harness(FixedSyncPeerPolicy(nextDevice = remoteDevice))
        val syncId = h.pendingSync()
        h.pending.deleteSync(syncId)

        h.runOnce()

        assertTrue(h.outbox.enqueued.isEmpty())
        assertNull(attemptOf(syncId))
    }

    @Test
    fun satisfiedSync_withOnlyUnlinkedCandidate_isDroppedOnNextDuePass() = runTest {
        val h = harness(devices = listOf(remoteDevice), unlinked = setOf(remoteDevice))
        val syncId = h.pendingSync()
        h.pending.deleteSync(syncId)

        h.runOnce()

        assertNull(
            attemptOf(syncId),
            "a satisfied sync is dropped instead of waiting for a link that will never be used",
        )
        assertTrue(h.outbox.enqueued.isEmpty())
    }

    @Test
    fun nack_declinesThatDevice_andAsksTheNextAtOnce() = runTest {
        val h = harness(devices = listOf(remoteDevice, otherDevice))
        val syncId = h.pendingSync()
        h.runOnce()
        val first = h.outbox.enqueued.single()
        h.kernel.processor.onDisposition(first.packetId, PacketNackReason.DECLINED)
        h.processor.onAttemptOutcome(
            OutboxOutcome.Nacked(
                OutboxTag.Sync(syncId),
                remoteDevice,
                first.packetId,
                PacketNackReason.DECLINED,
            ),
        )

        h.runOnce()

        assertEquals(setOf(remoteDevice), declinedDevices(syncId))
        assertEquals(listOf(remoteDevice, otherDevice), h.outbox.enqueued.map { it.target })
    }

    @Test
    fun reopen_onlyWhenEveryCandidateDeclined() = runTest {
        val h = harness(devices = listOf(remoteDevice, otherDevice))
        val syncId = h.pendingSync()
        stores.syncAttempts.addDeclined(syncId, remoteDevice)

        h.processor.reopen(syncId, remoteAccount)
        assertEquals(setOf(remoteDevice), declinedDevices(syncId), "mid-round: another device is untried")

        stores.syncAttempts.addDeclined(syncId, otherDevice)
        h.processor.reopen(syncId, remoteAccount)
        assertEquals(emptySet(), declinedDevices(syncId))
    }

    @Test
    fun attempt_expiresAfterTheSyncAttemptTimeout() = runTest {
        val h = harness()
        h.pendingSync()

        h.runOnce()

        val queued = h.outbox.enqueued.single()
        assertEquals(now + RouterConfig().syncAttemptTimeout, queued.expiresAt)
    }

    @Test
    fun unansweredAttempt_movesToTheNextDevice_withoutDecliningIt() = runTest {
        val h = harness(devices = listOf(remoteDevice, otherDevice))
        val syncId = h.pendingSync()
        h.runOnce()
        val tag = OutboxTag.Sync(syncId)
        val gone = h.outbox.enqueued.single()
        h.kernel.processor.onDisposition(gone.packetId)  // gone, like an expiry
        h.processor.onAttemptOutcome(
            OutboxOutcome.Expired(
                tag,
                remoteDevice,
                gone.packetId,
            ),
        )

        h.runOnce()

        assertEquals(listOf(remoteDevice, otherDevice), h.outbox.enqueued.map { it.target })
        assertEquals(emptySet(), declinedDevices(syncId), "a silent device isn't refusing")
    }

    @Test
    fun nonDeclineNack_isTreatedLikeExpiry() = runTest {
        val h = harness(devices = listOf(remoteDevice, otherDevice))
        val syncId = h.pendingSync()
        val tag = OutboxTag.Sync(syncId)

        h.processor.onAttemptOutcome(
            OutboxOutcome.Nacked(
                tag,
                remoteDevice,
                Uuid.random(),
                PacketNackReason.EXPIRED,
            ),
        )
        h.processor.onAttemptOutcome(
            OutboxOutcome.Nacked(
                tag,
                otherDevice,
                Uuid.random(),
                PacketNackReason.PERMANENT_PROTECTION_FAILED,
            ),
        )

        assertEquals(emptySet(), declinedDevices(syncId))
    }

    @Test
    fun lastSilentDevice_waitsForTheBackoff() = runTest {
        val h = harness()
        val syncId = h.pendingSync()
        h.runOnce()
        val backoff = nextAttemptAt()
        val gone = h.outbox.enqueued.single()
        h.kernel.processor.onDisposition(gone.packetId)

        h.processor.onAttemptOutcome(
            OutboxOutcome.Expired(
                OutboxTag.Sync(syncId),
                remoteDevice,
                gone.packetId,
            ),
        )

        assertEquals(backoff, nextAttemptAt(), "nobody else to ask: not every timeout")
    }

    @Test
    fun noLinkedCandidate_parksUntilALinkComesUp() = runTest {
        val h = harness(unlinked = setOf(remoteDevice))
        val syncId = h.pendingSync()
        h.processor.runIn(backgroundScope)
        runCurrent()
        assertTrue(h.outbox.enqueued.isEmpty(), "nobody is asked without a link")
        assertEquals(now + 30.seconds, nextAttemptAt())

        h.kernel.tor.setSessionState(endpointOf(remoteDevice), SessionPhase.CONNECTED)
        runCurrent()

        assertEquals(listOf(remoteDevice), h.outbox.enqueued.map { it.target }, "asked as soon as linked")
    }

    @Test
    fun noEligibleDevice_backsOffExponentially() = runTest {
        val h = harness(FixedSyncPeerPolicy(nextDevice = null))
        val syncId = h.pendingSync()

        h.runOnce()

        // No sendable candidate: the sync is inert, not dead — it backs off
        // exponentially (30s at attempts=0) instead of dying by age.
        assertTrue(h.outbox.enqueued.isEmpty())
        assertEquals(now + 30L.seconds, nextAttemptAt())
        assertEquals(1, attemptsOf(syncId))
    }

    @Test
    fun noEligibleDevice_backoffGrowsWithAttempts() = runTest {
        val h = harness(FixedSyncPeerPolicy(nextDevice = null))
        val syncId = h.pendingSync()
        stores.syncAttempts.recordAttempt(syncId, now)

        h.runOnce()

        // attempts=1 → 30 * 2^1 = 60s; the inert sync gets cheaper per round,
        // capped at an hour by RouterConfig.candidateMaxRetryDelay.
        assertTrue(h.outbox.enqueued.isEmpty())
        assertEquals(now + 60L.seconds, nextAttemptAt())
        assertEquals(2, attemptsOf(syncId))
    }

    @Test
    fun active_fromTheStartUntilTheRequestIsAnswered() = runTest {
        val h = harness()
        assertFalse(h.processor.active.first())
        val syncId = h.pendingSync()
        assertTrue(h.processor.active.first(), "waits for its first attempt")

        h.runOnce()
        assertTrue(h.processor.active.first(), "the request is out")
        val request = h.outbox.enqueued.single()
        h.processor.onAttemptOutcome(OutboxOutcome.Acked(OutboxTag.Sync(syncId), remoteDevice, request.packetId))

        assertFalse(h.processor.active.first())
    }

    @Test
    fun active_noCandidateLinked_endsWithTheFirstAttempt() = runTest {
        val h = harness(unlinked = setOf(remoteDevice))
        h.pendingSync()

        h.runOnce()

        assertFalse(h.processor.active.first())
    }

    @Test
    fun active_syncStartedAgain_doesNotWaitForAFirstAttempt() = runTest {
        val h = harness(unlinked = setOf(remoteDevice))
        val syncId = h.pendingSync()
        h.runOnce()

        h.processor.start(syncId, firstAttemptAt = now)

        assertFalse(h.processor.active.first())
    }

    @Test
    fun end_messageArrivedBeforeTheFirstAttempt_stopsAtOnce() = runTest {
        val h = harness(unlinked = setOf(remoteDevice))
        val syncId = h.pendingSync()

        h.processor.end(syncId)

        assertFalse(h.processor.active.first())
        assertNull(attemptOf(syncId))
    }

    @Test
    fun hurry_syncStillInItsGrace_isAskedForNow() = runTest {
        val h = harness()
        val syncId = h.pendingSync(firstAttemptAt = now + 60.seconds)
        h.runOnce()
        assertTrue(h.outbox.enqueued.isEmpty())

        h.processor.hurry(listOf(syncId))
        h.runOnce()

        assertEquals(remoteDevice, h.outbox.enqueued.single().target)
    }

    @Test
    fun hurry_syncAlreadyAskedFor_isNotAskedAgain() = runTest {
        val h = harness()
        val syncId = h.pendingSync()
        h.runOnce()
        val request = h.outbox.enqueued.single()
        h.processor.onAttemptOutcome(OutboxOutcome.Acked(OutboxTag.Sync(syncId), remoteDevice, request.packetId))

        h.processor.hurry(listOf(syncId))
        h.runOnce()

        assertEquals(1, h.outbox.enqueued.size)
    }

    @Test
    fun end_saysWhetherADeviceHadBeenAsked() = runTest {
        val h = harness()
        val waiting = h.pendingSync(firstAttemptAt = now + 60.seconds)
        val asked = h.pendingSync()
        h.runOnce()

        assertFalse(h.processor.end(waiting))
        assertTrue(h.processor.end(asked))
    }
}
