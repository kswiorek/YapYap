package org.yapyap.orchestrator.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultPendingSyncRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.routing.message.RecordingSyncRouter
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * A device added to an account that already belongs to rooms knows those rooms only from
 * the frontiers its own account's other devices ping: the sync row for such a room must be
 * mintable against real SQLite, whose `pending_syncs.room_id` references `rooms`.
 */
class PingFrontierUnknownRoomJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val ownAccount = AccountId("own-account")

    private fun coordinator(): Pair<DefaultSyncCoordinator, Pair<DefaultRoomRepository, DefaultPendingSyncRepository>> {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val syncs = DefaultPendingSyncRepository(db)
        val coordinator = DefaultSyncCoordinator(
            pipeline = FakeInboundMessagePipeline(),
            roomRepository = rooms,
            messageRepository = DefaultMessageRepository(db),
            pendingSyncRepository = syncs,
            messageCarrier = RecordingSyncRouter().messages,
            roomChanges = emptyFlow(),
            publishedJoins = emptyFlow(),
            identityChanges = emptyFlow(),
            clock = FakeClock(epochSeconds(1_000L)),
            orchestratorConfig = MutableStateFlow(OrchestratorConfig()),
        )
        return coordinator to (rooms to syncs)
    }

    @Test
    fun pingedFrontierOfAnUnknownRoom_mintsAPlaceholderRoomAndASyncRow() = runTest {
        val (coordinator, repos) = coordinator()
        val (rooms, syncs) = repos
        val room = RoomId(Uuid.random())
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(room, listOf(tip), senderAccount = ownAccount)

        assertEquals(RoomType.UNKNOWN, assertNotNull(rooms.roomOf(room)).type)
        assertNotNull(syncs.findSyncByTarget(room, tip), "the sync row exists, chasing the tip")
    }

    @Test
    fun unknownRoomWithoutSender_stillMintsNothing() = runTest {
        val (coordinator, repos) = coordinator()
        val (rooms, _) = repos
        val room = RoomId(Uuid.random())

        coordinator.requestFrontierSync(room, listOf(MessageId(Uuid.random())), senderAccount = null)

        assertNull(rooms.roomOf(room), "a row that could never be sent leaves no placeholder either")
    }
}
