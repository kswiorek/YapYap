package org.yapyap.persistence

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.read.DefaultReadTipStore
import org.yapyap.orchestrator.read.StoredReadPosition
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultPendingSyncRepository
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** SQL contracts of the read state: the stored tips, the held tips a walk starts from, and rooms missing their newest. */
class ReadTipQueriesJvmTest {
    private val connection = openMemoryDatabase()
    private val database = connection.database
    private val room = RoomId(Uuid.random())
    private val otherRoom = RoomId(Uuid.random())
    private val messages = DefaultMessageRepository(database)
    private var tick = 0L

    @AfterTest
    fun closeDb() = connection.driver.close()

    private suspend fun seed() {
        seedLocalAccountAndDevice(database, FixtureAccountId, FixtureDevicePeerId)
        seedRoom(database, room)
        seedRoom(database, otherRoom)
    }

    private suspend fun store(
        parents: List<MessageId> = emptyList(),
        inRoom: RoomId = room,
        orphaned: Boolean = false,
        state: VerificationState = VerificationState.VERIFIED,
    ): MessageId {
        val id = MessageId(Uuid.random())
        val payload = DagPayload.Text(
            messageId = id,
            roomId = inRoom,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = parents,
            createdAt = epochSeconds(++tick),
            text = "m",
        )
        messages.insert(payload, isOrphaned = orphaned, ancestryComplete = !orphaned, verificationState = state)
        return id
    }

    private fun id() = MessageId(Uuid.random())

    @Test
    fun readTipStore_replace_keepsTheLastPositionOfEachRoom() = runTest {
        val store = DefaultReadTipStore(database)
        assertEquals(StoredReadPosition.NOTHING, store.position(room))
        val both = id()
        store.replace(room, StoredReadPosition(ReadPosition(setOf(id()), setOf(id()), setOf(id())), baselineKnown = false))
        val last = StoredReadPosition(ReadPosition(setOf(both, id()), setOf(id()), setOf(both)), baselineKnown = true)
        store.replace(room, last)
        val nothingRead = StoredReadPosition(ReadPosition.NOTHING, baselineKnown = true)
        store.replace(otherRoom, nothingRead)

        assertEquals(last, store.position(room))
        assertEquals(mapOf(room to last, otherRoom to nothingRead), store.positions())
    }

    @Test
    fun findHeldHistory_tellsTheFrontierTheOpenEndsAndTheHoles() = runTest {
        seed()
        val base = store()
        val left = store(listOf(base))
        val pending = store(listOf(base), state = VerificationState.PENDING)
        val hole = id()
        val orphan = store(listOf(hole), orphaned = true)
        val beforeRejected = store(listOf(base))
        store(listOf(beforeRejected), state = VerificationState.REJECTED)
        store(inRoom = otherRoom)

        val held = messages.findHeldHistory(room)

        assertEquals(setOf(left, beforeRejected), held.frontier)
        assertEquals(setOf(left, pending, orphan, beforeRejected), held.tips.map { it.payload.messageId }.toSet())
        assertEquals(setOf(hole), held.missing)
    }

    @Test
    fun roomsMissingNewest_olderHole_doesNotListItsRoom() = runTest {
        seed()
        val syncs = DefaultPendingSyncRepository(database)
        val hole = id()
        store(listOf(hole), orphaned = true)
        syncs.insertSync(SyncId(Uuid.random()), room, hole, listOf(FixtureAccountId))
        assertTrue(syncs.roomsMissingNewest().isEmpty())

        val newest = SyncId(Uuid.random())
        syncs.insertSync(newest, otherRoom, id(), listOf(FixtureAccountId))
        assertEquals(setOf(otherRoom), syncs.roomsMissingNewest())

        syncs.deleteSync(newest)
        assertTrue(syncs.roomsMissingNewest().isEmpty())
    }

    @Test
    fun pendingSyncs_changes_announceEachInsertAndDelete() = runTest {
        seed()
        val syncs = DefaultPendingSyncRepository(database)
        val sync = SyncId(Uuid.random())
        for (change in listOf<suspend () -> Unit>(
            { syncs.insertSync(sync, room, id(), listOf(FixtureAccountId)) },
            { syncs.deleteSync(sync) },
        )) {
            val heard = launch { syncs.changes.first() }
            runCurrent()
            change()
            heard.join()
        }
    }
}
