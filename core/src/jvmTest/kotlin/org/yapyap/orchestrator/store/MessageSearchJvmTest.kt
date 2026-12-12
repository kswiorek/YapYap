package org.yapyap.orchestrator.store

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedAccess
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedRemovalBoundaries
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

/**
 * Full-text search against a real SQLite with FTS5 (docs/message-storage.md §5): what gets indexed, how
 * input is matched, the render policy, and that projection rewrites keep the index in step.
 */
class MessageSearchJvmTest {
    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val room = RoomId(Uuid.random())
    private val otherRoom = RoomId(Uuid.random())
    private val removedAccount = AccountId("removed-account")
    private var tick = 1L

    private lateinit var db: YapYapDatabase
    private lateinit var messages: DefaultMessageRepository
    private lateinit var rooms: DefaultRoomRepository

    private suspend fun open() {
        connection = openMemoryDatabase()
        db = connection!!.database
        messages = DefaultMessageRepository(db)
        rooms = DefaultRoomRepository(db)
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        DefaultIdentityStore(db, DeviceType.DESKTOP).upsertChainAccount(
            removedAccount, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, "removed",
        )
        for (id in listOf(room, otherRoom)) {
            rooms.ensureRoomExists(id, RoomType.TEXT_CHANNEL, "room")
            rooms.upsertMember(id, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
            seedAccess(db, id, FixtureAccountId)
        }
    }

    private fun attachment(name: String) = DagPayload.Attachment(
        fileId = FileId(name.padEnd(64, 'a').take(64).lowercase().map { if (it in "0123456789abcdef") it else 'a' }.joinToString("")),
        fileName = name,
        mimeType = null,
        totalBytes = 1L,
    )

    private fun text(
        body: String,
        inRoom: RoomId = room,
        sender: AccountId = FixtureAccountId,
        attachments: List<DagPayload.Attachment> = emptyList(),
        threadRoot: MessageId? = null,
        threadName: String? = null,
        parents: List<MessageId> = emptyList(),
        at: Long = tick++,
    ) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = inRoom,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(at),
        text = body,
        attachments = attachments,
        threadRoot = threadRoot,
        threadName = threadName,
        authorSignature = byteArrayOf(1, 2, 3),
    )

    private suspend fun store(
        node: DagPayload,
        verdict: VerificationState = VerificationState.VERIFIED,
    ): DagPayload {
        messages.insert(node, isOrphaned = false, ancestryComplete = true, verificationState = verdict)
        return node
    }

    private suspend fun search(
        query: String,
        inRoom: RoomId? = null,
        limit: Int = 50,
        after: MessageCursor? = null,
    ): List<MessageId> =
        messages.searchRenderable(query, inRoom, after, limit).map { it.payload.messageId }

    private fun ftsRowCount(): Long =
        db.messageQueries.let {
            connection!!.driver.executeQuery(
                null, "SELECT COUNT(*) FROM message_fts", { cursor ->
                    cursor.next()
                    app.cash.sqldelight.db.QueryResult.Value(cursor.getLong(0))
                }, 0,
            ).value!!
        }

    @Test
    fun search_findsByWord_prefixAndCase() = runTest {
        open()
        val hit = store(text("The quick brown fox"))
        store(text("something else"))

        assertEquals(listOf(hit.messageId), search("fox"))
        assertEquals(listOf(hit.messageId), search("QUI"))
        assertEquals(listOf(hit.messageId), search("brown quick"))
        assertEquals(emptyList(), search("quick cat"))
    }

    @Test
    fun search_limitOutsideTheAllowedRange_isRejected() = runTest {
        open()
        store(text("fox"))

        for (bad in listOf(-1, 0, MessageSearchQuery.MAX_LIMIT + 1)) {
            assertFailsWith<IllegalArgumentException>("limit $bad") { search("fox", limit = bad) }
        }
        assertEquals(1, search("fox", limit = MessageSearchQuery.MAX_LIMIT).size)
    }

    @Test
    fun search_diacriticFreeSpelling_findsPolishWord() = runTest {
        open()
        val hit = store(text("Mój żółw ma na imię Zażółć"))

        assertEquals(listOf(hit.messageId), search("zolw"))
        assertEquals(listOf(hit.messageId), search("żółw"))
        assertEquals(listOf(hit.messageId), search("zazol"))
    }

    @Test
    fun search_findsByAttachmentFileNameAndThreadName() = runTest {
        open()
        val withFile = store(text("see attached", attachments = listOf(attachment("Quarterly-Report.pdf"))))
        val thread = store(text("kickoff", threadRoot = MessageId(Uuid.random()), threadName = "Holiday planning"))

        assertEquals(listOf(withFile.messageId), search("quarterly"))
        assertEquals(listOf(withFile.messageId), search("report pdf"))
        assertEquals(listOf(thread.messageId), search("holiday"))
    }

    @Test
    fun search_eventsAndOpaqueNodes_areNotIndexed() = runTest {
        open()
        store(
            DagPayload.RoomEvent(
                messageId = MessageId(Uuid.random()),
                roomId = room,
                senderAccountId = FixtureAccountId,
                authorDeviceId = FixtureDevicePeerId,
                prevIds = emptyList(),
                createdAt = epochSeconds(1L),
                eventBytes = "needle".encodeToByteArray(),
                authorSignature = byteArrayOf(1),
            ),
        )
        val readable = text("needle")
        val opaque = DagPayload.decode(readable.encodeNode(bodyVersion = 2, body = byteArrayOf(5, 6)))
        store(opaque)

        assertEquals(0L, ftsRowCount())
        assertEquals(emptyList(), search("needle"))
    }

    @Test
    fun search_rejectedMessage_isNeverReturned() = runTest {
        open()
        store(text("forged needle"), VerificationState.REJECTED)
        val ok = store(text("honest needle"))

        assertEquals(listOf(ok.messageId), search("needle"))
    }

    @Test
    fun search_unsupportedMessage_isNeverReturned() = runTest {
        open()
        store(text("hidden needle"), VerificationState.UNSUPPORTED)
        val ok = store(text("honest needle"))

        assertEquals(listOf(ok.messageId), search("needle"))
    }

    @Test
    fun search_roomOfUnsupportedType_isNeverReturned() = runTest {
        open()
        val future = RoomId(Uuid.random())
        rooms.ensureRoomExists(future, RoomType.UNSUPPORTED, "future")
        rooms.upsertMember(future, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, future, FixtureAccountId)
        store(text("future needle", inRoom = future))
        val ok = store(text("honest needle"))

        assertEquals(listOf(ok.messageId), search("needle"))
    }

    @Test
    fun search_neverMember_isNeverReturned() = runTest {
        open()
        store(text("stranger needle", sender = AccountId("stranger")))

        assertEquals(emptyList(), search("needle"))
    }

    @Test
    fun search_removedMember_isFoundOnlyInsideTheMemberEra() = runTest {
        open()
        val era = store(text("era needle", sender = removedAccount))
        val removal = store(text("removal", sender = removedAccount, parents = listOf(era.messageId)))
        rooms.upsertMember(room, removedAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal.messageId)
        seedRemovalBoundaries(db, room, removedAccount, removal.messageId)
        store(text("post needle", sender = removedAccount, parents = listOf(removal.messageId)))
        store(text("backdated needle", sender = removedAccount, parents = listOf(era.messageId)))

        assertEquals(listOf(era.messageId), search("needle"))
        assertEquals(listOf(era.messageId), search("needle", room))
    }

    @Test
    fun search_removedMemberInOneRoom_doesNotAffectTheSameAccountInAnother() = runTest {
        open()
        val era = store(text("era needle", sender = removedAccount))
        val removal = store(text("removal", sender = removedAccount, parents = listOf(era.messageId)))
        rooms.upsertMember(room, removedAccount, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal.messageId)
        seedRemovalBoundaries(db, room, removedAccount, removal.messageId)
        rooms.upsertMember(otherRoom, removedAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, otherRoom, removedAccount)
        val elsewhere = store(text("active needle", inRoom = otherRoom, sender = removedAccount))
        // A post-removal message in `room` stays hidden even though the account is ACTIVE in `otherRoom`.
        store(text("post needle", sender = removedAccount, parents = listOf(removal.messageId)))

        assertEquals(setOf(era.messageId, elsewhere.messageId), search("needle").toSet())
    }

    @Test
    fun search_roomFilter_limitsToThatRoom_andNullSearchesAll() = runTest {
        open()
        val here = store(text("needle here"))
        val there = store(text("needle there", inRoom = otherRoom))

        assertEquals(listOf(here.messageId), search("needle", room))
        assertEquals(listOf(there.messageId), search("needle", otherRoom))
        assertEquals(setOf(here.messageId, there.messageId), search("needle").toSet())
    }

    @Test
    fun search_provisionalUnknownRoom_isLeftOut() = runTest {
        open()
        val provisional = RoomId(Uuid.random())
        rooms.ensureRoomExists(provisional, RoomType.UNKNOWN, "unfolded")
        rooms.upsertMember(provisional, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, provisional, FixtureAccountId)
        store(text("needle", inRoom = provisional))

        assertEquals(emptyList(), search("needle"))
    }

    @Test
    fun search_newestFirst_regardlessOfHowWellItMatches_andLimitApplies() = runTest {
        open()
        val older = store(text("needle", at = 1L))
        val weaker = store(text("needle ".padEnd(300, 'x') + " tail with many other words around", at = 3L))
        val newer = store(text("needle", at = 2L))

        assertEquals(listOf(weaker.messageId, newer.messageId, older.messageId), search("needle"))
        assertEquals(1, search("needle", limit = 1).size)
    }

    @Test
    fun search_withCursor_continuesStrictlyAfterThePreviousPage_untilItRunsOut() = runTest {
        open()
        val stored = (1L..5L).map { store(text("needle", at = it)) }.reversed()

        val first = messages.searchRenderable("needle", null, null, 2)
        val second = messages.searchRenderable("needle", null, first.last().cursor(), 2)
        val third = messages.searchRenderable("needle", null, second.last().cursor(), 2)

        assertEquals(stored.map { it.messageId }, (first + second + third).map { it.payload.messageId })
        assertEquals(1, third.size)
    }

    @Test
    fun search_cursorOnTheOldestHit_returnsNothing() = runTest {
        open()
        val only = store(text("needle", at = 1L))

        assertEquals(emptyList(), search("needle", after = MessageCursor(only.createdAt, only.messageId)))
    }

    private fun StoredMessage.cursor() = MessageCursor(payload.createdAt, payload.messageId)

    @Test
    fun search_maliciousInput_neverThrowsAndNeverMatchesSyntax() = runTest {
        open()
        store(text("plain words"))
        val inputs = listOf(
            "\"", "\"\"\"", "OR", "a OR", "NEAR(", "NEAR(a b)", "*", "**", "-", "-a", "a:b", "body:plain",
            "{body}:plain", "(", ")", "^plain", "plain AND NOT", "\u0000", "' OR 1=1 --", "x\"y\"*z",
        )
        for (input in inputs) {
            search(input)
            search(input, room)
        }
        assertEquals(emptyList(), search("body:plain"), "a column filter is not syntax")
        assertEquals(emptyList(), search(""))
        assertEquals(emptyList(), search("   "))
    }

    @Test
    fun rewriteProjections_replacesTheSearchRow_withoutDuplicates() = runTest {
        open()
        val node = store(text("alpha beta")) as DagPayload.Text

        messages.rewriteProjections(listOf(node, node))
        messages.rewriteProjections(listOf(node))

        assertEquals(1L, ftsRowCount())
        assertEquals(listOf(node.messageId), search("beta"))
    }

    @Test
    fun reprojection_indexesAStaleRow() = runTest {
        open()
        val node = store(text("zażółć gęślą")) as DagPayload.Text
        connection!!.driver.execute(null, "DELETE FROM message_fts", 0)
        connection!!.driver.execute(null, "UPDATE messages SET projection_version = 1", 0)
        assertEquals(emptyList(), search("zazolc"))

        MessageReprojector(messages).run()

        assertEquals(listOf(node.messageId), search("zazolc"))
        assertEquals(1L, ftsRowCount())
    }
}
