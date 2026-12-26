package org.yapyap.routing.outbound

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.test.runTest
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.TransferId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.routing.store.DefaultPacketOutbox
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PushWakeMark
import org.yapyap.routing.store.RetryClass
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class OutboxSchedulingJvmTest {

    private var connection: org.yapyap.persistence.DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private fun envelope(
        packetId: Uuid,
        target: PeerId,
        now: Long,
        type: PacketType = PacketType.MESSAGE
    ): BinaryEnvelope = BinaryEnvelope(
        packetId = packetId,
        packetType = type,
        dispositionRequested = true,
        createdAt = epochSeconds(now),
        expiresAt = epochSeconds(now + 3_600),
        source = PeerId("r23localaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
        target = target,
        routingHeader = ByteArray(16) { 7 },
        content = ByteArray(0),
        signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
    )

    /** Read from the rows, those columns lie behind each packet's bytes: every pass would load the whole queue. */
    @Test
    fun duePass_readsOnlyTheIndex() {
        connection = openMemoryDatabase()
        val columns = "packet_id, target_device_id, retry_count, tag_kind, tag_id, retry_class"
        val due = "SELECT $columns FROM outbox INDEXED BY outbox_due_idx WHERE next_retry_at <= 5"
        val queries = listOf(
            "$due AND (tag_kind IS NULL OR tag_kind NOT IN (3)) ORDER BY next_retry_at ASC, packet_id ASC LIMIT 9",
            "$due AND tag_kind IN (3) ORDER BY next_retry_at ASC, packet_id ASC LIMIT 9",
            "SELECT next_retry_at FROM outbox ORDER BY next_retry_at ASC LIMIT 1",
        )
        for (query in queries) {
            val plan = connection!!.driver.executeQuery(null, "EXPLAIN QUERY PLAN $query", { cursor ->
                val steps = mutableListOf<String?>()
                while (cursor.next().value) steps += cursor.getString(3)
                QueryResult.Value(steps.toList())
            }, 0).value
            val reads = plan.filterNotNull().filter { "outbox" in it }
            assertTrue(reads.isNotEmpty() && reads.all { "COVERING INDEX outbox_due_idx" in it }, "$query: $plan")
        }
    }

    @Test
    fun fairDue_busyTargetHidden() = runTest {
        connection = openMemoryDatabase()
        val outbox = DefaultPacketOutbox(connection!!.database)
        val now = epochSeconds(10_000L)
        val peerA = PeerId("r23peeraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val peerB = PeerId("r23peerbaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        repeat(40) {
            outbox.enqueue(envelope(Uuid.random(), peerA, 10_000L), nextRetryAt = now)
        }
        val bId = Uuid.random()
        outbox.enqueue(envelope(bId, peerB, 10_000L), nextRetryAt = now)

        // A capped at 2 in flight: hide A, B must still be claimed.
        val due = outbox.listDueIds(now, nonFileLimit = 100, fileLimit = 100, excludeTargets = listOf(peerA))
        assertTrue(due.any { it.packetId == bId }, "B hidden behind capped A must still be due")
        assertTrue(due.none { it.target == peerA }, "busy target hidden")
    }

    @Test
    fun messageBeforeChunks_samePeer() = runTest {
        connection = openMemoryDatabase()
        val outbox = DefaultPacketOutbox(connection!!.database)
        val now = epochSeconds(10_000L)
        val peer = PeerId("r23peeraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        repeat(16) {
            val id = Uuid.random()
            outbox.enqueue(
                envelope(id, peer, 10_000L, PacketType.FILE),
                nextRetryAt = now,
                tag = OutboxTag.FileTransfer(TransferId(Uuid.random())),
                retryClass = RetryClass.FLAT,
            )
        }
        val msgId = Uuid.random()
        outbox.enqueue(envelope(msgId, peer, 10_000L), nextRetryAt = now)

        val due = outbox.listDueIds(now, nonFileLimit = 100, fileLimit = 100)
        assertTrue(due.isNotEmpty())
        assertEquals(msgId, due.first().packetId, "text message goes out before chunk rows")
    }

    @Test
    fun markerUsesMessageDelay_chunkUsesFlat() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val outbox = DefaultPacketOutbox(db)
        val now = epochSeconds(10_000L)
        val peer = PeerId("r23peeraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val tor = org.yapyap.transport.tor.RecordingTorTransport()
        val identity = org.yapyap.routing.router.FakeIdentityResolverForRouter(
            localDevice = org.yapyap.protocol.identity.DeviceIdentity(
                peer,
                org.yapyap.protocol.identity.SigningPublicKey(byteArrayOf(1)),
                org.yapyap.protocol.identity.EncryptionPublicKey(byteArrayOf(2)),
            ),
            torByPeer = mutableMapOf(peer to TorEndpoint("peer.onion", 80)),
        )
        val processor = org.yapyap.routing.router.outboxProcessorUnderTest(
            tor = tor,
            outbox = outbox,
            identity = identity,
            clock = FakeClock(now),
        )
        val markerId = Uuid.random()
        outbox.enqueue(
            envelope(markerId, peer, 10_000L, PacketType.FILE),
            nextRetryAt = now,
            tag = OutboxTag.FileTransfer(TransferId(Uuid.random())),
            retryClass = RetryClass.STANDARD,
        )
        val chunkId = Uuid.random()
        outbox.enqueue(
            envelope(chunkId, peer, 10_000L, PacketType.FILE),
            nextRetryAt = now,
            tag = OutboxTag.FileTransfer(TransferId(Uuid.random())),
            retryClass = RetryClass.FLAT,
        )
        // First attempt to record baseline, then retry to observe the delay branch.
        outbox.recordAttempt(markerId, now, now)
        outbox.recordAttempt(chunkId, now, now)
        processor.processDue()
        val markerNext = outbox.getByPacketId(markerId)?.nextRetryAt
        val chunkNext = outbox.getByPacketId(chunkId)?.nextRetryAt
        // Chunk retries at the flat file delay; marker follows the message schedule (Tor 60s here).
        assertEquals(now + org.yapyap.routing.router.RouterConfig().fileChunkRetryDelay, chunkNext)
        assertTrue(markerNext != null && markerNext != chunkNext, "marker uses message schedule, not flat")
    }

    @Test
    fun pushWakeMark_goesFromWantedToOwed_andBack() = runTest {
        connection = openMemoryDatabase()
        val outbox = DefaultPacketOutbox(connection!!.database)
        val now = epochSeconds(10_000L)
        val phone = PeerId("wakephoneaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val otherPhone = PeerId("wakeotheraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val message = OutboxTag.Message(MessageId(Uuid.random()))
        val wanted = envelope(Uuid.random(), phone, 10_000L)
        val unwanted = envelope(Uuid.random(), phone, 10_000L)
        val other = envelope(Uuid.random(), otherPhone, 10_000L)
        outbox.enqueue(wanted, now, pushWake = PushWakeMark.WANTED, tag = message)
        outbox.enqueue(unwanted, now, tag = message)
        outbox.enqueue(other, now, pushWake = PushWakeMark.WANTED, tag = message)

        assertFalse(outbox.markWakeOwed(unwanted.packetId))
        assertTrue(outbox.markWakeOwed(wanted.packetId))
        assertFalse(outbox.markWakeOwed(wanted.packetId), "owed already")
        assertTrue(outbox.hasOwedWake(phone, now))
        assertFalse(outbox.hasOwedWake(phone, wanted.expiresAt), "expired")
        assertEquals(listOf(phone), outbox.targetsOwedWakes())

        outbox.resetOwedWakes(phone)
        assertEquals(PushWakeMark.WANTED, outbox.getByPacketId(wanted.packetId)?.pushWake)

        outbox.clearWakes(message, listOf(phone))
        assertFalse(outbox.markWakeOwed(wanted.packetId))
        assertTrue(outbox.markWakeOwed(other.packetId), "another account's phone")
    }

    @Test
    fun clearOwedWakes_theOwedRowsOfThatPhone_wantNoWakeAnyMore() = runTest {
        connection = openMemoryDatabase()
        val outbox = DefaultPacketOutbox(connection!!.database)
        val now = epochSeconds(10_000L)
        val phone = PeerId("wakephoneaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val otherPhone = PeerId("wakeotheraaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val owed = envelope(Uuid.random(), phone, 10_000L)
        val wanted = envelope(Uuid.random(), phone, 10_000L)
        val other = envelope(Uuid.random(), otherPhone, 10_000L)
        for (row in listOf(owed, wanted, other)) {
            outbox.enqueue(row, now, pushWake = PushWakeMark.WANTED, tag = OutboxTag.Message(MessageId(Uuid.random())))
        }
        outbox.markWakeOwed(owed.packetId)
        outbox.markWakeOwed(other.packetId)

        outbox.clearOwedWakes(phone)

        assertEquals(PushWakeMark.NONE, outbox.getByPacketId(owed.packetId)?.pushWake)
        assertEquals(PushWakeMark.WANTED, outbox.getByPacketId(wanted.packetId)?.pushWake)
        assertEquals(listOf(otherPhone), outbox.targetsOwedWakes())
    }
}
