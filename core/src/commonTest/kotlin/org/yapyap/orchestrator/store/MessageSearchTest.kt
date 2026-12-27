package org.yapyap.orchestrator.store

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.persistence.ChatWorld
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

/**
 * Full-text search against a real SQLite with FTS5 (docs/modules/message-storage.md §5): what gets indexed, how
 * input is matched, the render policy, and that projection rewrites keep the index in step.
 */
class MessageSearchTest {
    private val world = ChatWorld()
    private val messages = world.messages
    private val room = world.room
    private val otherRoom = world.addRoom()
    private val removedAccount = AccountId("removed-account")

    @AfterTest
    fun closeDb() = world.close()

    private suspend fun open() {
        world.join()
        world.join(room = otherRoom)
        world.account(removedAccount)
    }

    private fun attachment(name: String) = MessageAttachment(
        fileId = FileId(name.padEnd(64, 'a').take(64).lowercase().map { if (it in "0123456789abcdef") it else 'a' }.joinToString("")),
        fileName = name,
        mimeType = null,
        totalBytes = 1L,
    )

    private fun text(
        body: String,
        inRoom: RoomId = room,
        sender: AccountId = world.me,
        attachments: List<MessageAttachment> = emptyList(),
        threadRoot: MessageId? = null,
        threadName: String? = null,
        parents: List<MessageId> = emptyList(),
        at: Long? = null,
    ): DagPayload.Text {
        val node = world.text(
            sender, parents, inRoom,
            body = body, attachments = attachments, threadRoot = threadRoot, threadName = threadName,
        )
        return if (at == null) node else node.copy(createdAt = epochSeconds(at))
    }

    private suspend fun <T : DagPayload> store(node: T, verdict: VerificationState = VerificationState.VERIFIED): T =
        world.store(node, verdict)

    private suspend fun search(
        query: String,
        inRoom: RoomId? = null,
        limit: Int = 50,
        after: MessageCursor? = null,
    ): List<MessageId> =
        messages.searchRenderable(query, inRoom, after, limit).map { it.payload.messageId }

    private fun ftsRowCount(): Long = world.number("SELECT COUNT(*) FROM message_fts")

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
                senderAccountId = world.me,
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
        val future = world.addRoom(RoomType.UNSUPPORTED)
        world.join(room = future)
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
        world.remove(removedAccount, removal.messageId)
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
        world.remove(removedAccount, removal.messageId)
        world.join(removedAccount, otherRoom)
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
        val provisional = world.addRoom(RoomType.UNKNOWN)
        world.join(room = provisional)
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
        val second = messages.searchRenderable("needle", null, first.last().cursor, 2)
        val third = messages.searchRenderable("needle", null, second.last().cursor, 2)

        assertEquals(stored.map { it.messageId }, (first + second + third).map { it.payload.messageId })
        assertEquals(1, third.size)
    }

    @Test
    fun search_cursorOnTheOldestHit_returnsNothing() = runTest {
        open()
        val only = store(text("needle", at = 1L))

        assertEquals(emptyList(), search("needle", after = MessageCursor(only.createdAt, only.messageId)))
    }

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
        val node = store(text("alpha beta"))

        messages.rewriteProjections(listOf(node, node))
        messages.rewriteProjections(listOf(node))

        assertEquals(1L, ftsRowCount())
        assertEquals(listOf(node.messageId), search("beta"))
    }

    @Test
    fun reprojection_indexesAStaleRow() = runTest {
        open()
        val node = store(text("zażółć gęślą"))
        world.execute("DELETE FROM message_fts")
        world.execute("UPDATE messages SET projection_version = 1")
        assertEquals(emptyList(), search("zazolc"))

        MessageReprojector(messages).run()

        assertEquals(listOf(node.messageId), search("zazolc"))
        assertEquals(1L, ftsRowCount())
    }
}
