package org.yapyap.routing.outbound

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class RetryLoopTest {

    private val targetPeer =
        PeerId("outboxlooptargetcccccccccccccccccccccccccccccccccccccccccccccccccc")

    @Test
    fun runIn_processDueFailure_doesNotStopLoop() = runBlocking {
        var calls = 0
        val outbox = TrackingPacketOutbox()
        val loop = RetryLoop(
            earliestPendingRetryAt = { outbox.earliestPendingRetryAt() },
            clock = FakeClock(epochSeconds(1_000L)),
            processDue = {
                calls++
                if (calls == 1) {
                    error("boom")
                }
            },
            maxIdlePoll = MutableStateFlow(1.seconds),
        )

        val scope = CoroutineScope(SupervisorJob())
        val job = loop.runIn(scope)
        delay(2_500.milliseconds)
        job.cancel()
        scope.cancel()

        assertTrue(calls >= 2, "expected retry loop to survive processDue failure, calls=$calls")
    }

    @Test
    fun runIn_processDueKeepsFailingWithRowsDue_waitsBetweenTries() = runBlocking {
        var calls = 0
        val outbox = TrackingPacketOutbox()
        seedFutureOutboxEntry(outbox, nextRetryAt = 1_000L)
        val loop = RetryLoop(
            earliestPendingRetryAt = { outbox.earliestPendingRetryAt() },
            clock = FakeClock(epochSeconds(1_000L)),
            processDue = {
                calls++
                error("disk full")
            },
            maxIdlePoll = MutableStateFlow(200.milliseconds),
        )

        val scope = CoroutineScope(SupervisorJob())
        val job = loop.runIn(scope)
        delay(1.seconds)
        job.cancel()
        scope.cancel()

        assertTrue(calls in 2..6, "a pass that fails is tried again after the idle poll, calls=$calls")
    }

    @Test
    fun notifyChanged_wakesBeforeIdleTimeout() = runBlocking {
        var calls = 0
        val outbox = TrackingPacketOutbox()
        seedFutureOutboxEntry(outbox, nextRetryAt = 99_999L)

        val loop = RetryLoop(
            earliestPendingRetryAt = { outbox.earliestPendingRetryAt() },
            clock = FakeClock(epochSeconds(1_000L)),
            processDue = { calls++ },
            maxIdlePoll = MutableStateFlow(60.seconds),
        )

        val scope = CoroutineScope(SupervisorJob())
        val job = loop.runIn(scope)
        delay(300.milliseconds)
        loop.notifyChanged()
        delay(300.milliseconds)
        job.cancel()
        scope.cancel()

        assertTrue(calls >= 2, "expected notifyChanged to wake loop early, calls=$calls")
    }

    @Test
    fun sleepsUntilEarliestRetryAt() = runBlocking {
        var calls = 0
        val outbox = TrackingPacketOutbox()
        seedFutureOutboxEntry(outbox, nextRetryAt = 1_003L)

        val loop = RetryLoop(
            earliestPendingRetryAt = { outbox.earliestPendingRetryAt() },
            clock = FakeClock(epochSeconds(1_000L)),
            processDue = { calls++ },
            maxIdlePoll = MutableStateFlow(60.seconds),
        )

        val scope = CoroutineScope(SupervisorJob())
        val job = loop.runIn(scope)
        delay(3_500.milliseconds)
        job.cancel()
        scope.cancel()

        assertTrue(calls >= 2, "expected loop to wake near earliest retry time, calls=$calls")
    }

    private suspend fun seedFutureOutboxEntry(outbox: TrackingPacketOutbox, nextRetryAt: Long) {
        outbox.enqueue(
            envelope = BinaryEnvelope(
                packetId = Uuid.random(),
                packetType = PacketType.MESSAGE,
                dispositionRequested = true,
                createdAt = epochSeconds(1_000L),
                expiresAt = epochSeconds(9_999L),
                source = targetPeer,
                target = targetPeer,
                routingHeader = byteArrayOf(0x01),
                content = ByteArray(0),
                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
            ),
            nextRetryAt = epochSeconds(nextRetryAt),
        )
    }
}
