package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The per-bit render predicate (docs/modules/spaces/spaces.md §C.2) against the real SQL: every row needs one
 * AccessBit by payload type (TEXT WRITE, CALL READ, REACTION REACT) and renders iff its author holds the
 * bit now or the row is inside the ancestor closure of the author's boundary for that bit. One negative
 * test per path — each hidden from every page, thread, summary, search, call list, `isRenderable` (the
 * notification path's check) and the marks read, and shown again after the re-grant.
 */
class RenderPredicatePerBitTest {

    private val world = ChatWorld()
    private val messages = world.messages
    private val room = world.room
    private val author = AccountId("author-account")

    @AfterTest
    fun closeDb() = world.close()

    private val read = maskOf(AccessBit.READ)
    private val write = maskOf(AccessBit.WRITE)
    private val react = maskOf(AccessBit.REACT)

    /** One author's four nodes, one per payload type, all hung from the same parents. */
    private class Subject(
        val text: MessageId,
        val threadText: MessageId,
        val threadRoot: MessageId,
        val call: MessageId,
        val reaction: MessageId,
    )

    /** The observer's root message every subject reacts to and every page cursor starts after. */
    private lateinit var root: DagPayload.Text

    private suspend fun open(
        authorStatus: RoomMemberStatus? = RoomMemberStatus.ACTIVE,
        authorBits: Int = StandardAccessMask,
    ) {
        world.join()
        root = world.store(world.text(body = "anchor"))
        if (authorStatus != null) world.join(author, status = authorStatus, mask = authorBits)
    }

    /** A node of the observer standing for a control event (boundary, ban, archive): only ids and edges matter. */
    private suspend fun standIn(parents: List<MessageId>): MessageId =
        world.store(world.text(parents = parents, body = "anchor")).messageId

    private suspend fun seedSubject(sender: AccountId, parents: List<MessageId>): Subject {
        val threadRoot = standIn(listOf(root.messageId))
        val text = world.text(sender, parents, body = "needle main")
        val threadText = world.text(sender, parents, body = "needle thread", threadRoot = threadRoot)
        val call = world.call(sender, parents)
        val reaction = world.reaction(root.messageId, sender, parents)
        world.store(text, threadText, call, reaction)
        return Subject(text.messageId, threadText.messageId, threadRoot, call.messageId, reaction.messageId)
    }

    /** Every read that shows a TEXT row: the verdict of each, by name. */
    private suspend fun textVerdicts(s: Subject): Map<String, Boolean> {
        val after = MessageCursor(root.createdAt, root.messageId)
        return mapOf(
            "pageDesc" to (s.text in idsOf(messages.renderableMessagesInRoom(room, 100))),
            "pageAsc" to (s.text in idsOf(messages.renderableMessagesInRoomAfter(room, 100, after))),
            "threadDesc" to (s.threadText in idsOf(messages.renderableThreadMessages(room, s.threadRoot, 100))),
            "threadAsc" to
                    (s.threadText in idsOf(messages.renderableThreadMessagesAfter(room, s.threadRoot, 100, after))),
            "threadSummary" to (messages.threadSummaries(room, s.threadRoot).sumOf { it.replyCount } > 0),
            "searchMain" to (s.text in idsOf(messages.searchRenderable("needle", room, null, 100))),
            "searchThread" to (s.threadText in idsOf(messages.searchRenderable("needle", null, null, 100))),
            "isRenderable" to messages.isRenderable(room, s.text),
            "isRenderableThread" to messages.isRenderable(room, s.threadText),
        )
    }

    private suspend fun callVerdicts(s: Subject): Map<String, Boolean> = mapOf(
        "callList" to (s.call in messages.renderableCallNodes(room).map { it.messageId }),
        "isRenderableCall" to messages.isRenderable(room, s.call),
    )

    private suspend fun reactionVerdicts(sender: AccountId): Map<String, Boolean> = mapOf(
        "marks" to messages.marksOf(room, listOf(root.messageId)).any { it.author == sender && it.key == "up" },
    )

    private fun assertAll(expected: Boolean, verdicts: Map<String, Boolean>, label: String) {
        assertEquals(
            verdicts.keys.associateWith { expected },
            verdicts,
            "$label: every path must say renderable=$expected",
        )
    }

    // ---- never granted ----

    @Test
    fun neverGrantedWrite_isHiddenEverywhere_andShownAfterTheGrant() = runTest {
        open(authorBits = read or react)
        val s = seedSubject(author, listOf(root.messageId))

        assertAll(false, textVerdicts(s), "write without WRITE")
        // Control: the bits the author does hold still render.
        assertAll(true, callVerdicts(s), "call with READ")
        assertAll(true, reactionVerdicts(author), "reaction with REACT")

        world.grant(author, read or write or react)
        assertAll(true, textVerdicts(s), "write after the grant")
    }

    @Test
    fun reactionWithoutReact_isHiddenFromMarks_andShownAfterTheGrant() = runTest {
        open(authorBits = read or write)
        val s = seedSubject(author, listOf(root.messageId))

        assertAll(false, reactionVerdicts(author), "reaction without REACT")
        assertAll(true, textVerdicts(s), "write with WRITE")

        world.grant(author, read or write or react)
        assertAll(true, reactionVerdicts(author), "reaction after the grant")
    }

    @Test
    fun callWithoutRead_neverMember_isHiddenFromTheCallList_andShownAfterTheGrant() = runTest {
        open(authorStatus = null)
        val s = seedSubject(author, listOf(root.messageId))

        assertAll(false, callVerdicts(s), "call by a never-member")
        assertAll(false, textVerdicts(s), "text by a never-member")
        assertAll(false, reactionVerdicts(author), "reaction by a never-member")

        world.join(author)
        assertAll(true, callVerdicts(s), "call after the member joins")
    }

    // ---- revoked ----

    @Test
    fun postRevocationWrite_isHidden_priorHistoryStays_andShownAfterTheRegrant() = runTest {
        open(authorBits = read or react)
        val before = seedSubject(author, listOf(root.messageId))
        val boundary = standIn(listOf(before.text, before.threadText))
        world.revoke(author, AccessBit.WRITE, boundary)
        val after = seedSubject(author, listOf(boundary))

        assertAll(true, textVerdicts(before), "write inside the revocation's closure")
        assertAll(false, textVerdicts(after), "write after the revocation")

        world.grant(author, read or write or react)
        world.clearBoundaries()
        assertAll(true, textVerdicts(after), "write after the re-grant")
    }

    @Test
    fun backdatedWrite_outsideTheRevocationClosure_isHidden_andShownAfterTheRegrant() = runTest {
        open(authorBits = read or react)
        val seen = seedSubject(author, listOf(root.messageId))
        val boundary = standIn(listOf(seen.text, seen.threadText))
        world.revoke(author, AccessBit.WRITE, boundary)
        // Chained onto pre-revocation history but concurrent with the revocation: not a member of its closure.
        val backdated = seedSubject(author, listOf(seen.text, seen.threadText))

        assertAll(true, textVerdicts(seen), "write the revocation had seen")
        assertAll(false, textVerdicts(backdated), "backdated write")

        world.grant(author, read or write or react)
        world.clearBoundaries()
        assertAll(true, textVerdicts(backdated), "backdated write after the re-grant")
    }

    @Test
    fun postRevocationReaction_isHiddenFromMarks_andShownAfterTheRegrant() = runTest {
        open()
        val seen = seedSubject(author, listOf(root.messageId))
        assertAll(true, reactionVerdicts(author), "reaction while REACT is held")

        val boundary = standIn(listOf(seen.reaction))
        world.revoke(author, AccessBit.REACT, boundary)
        world.grant(author, read or write)
        assertAll(true, reactionVerdicts(author), "reaction inside the closure")
        // The author's later reaction on the same key is the group's winner; it is outside the closure.
        seedSubject(author, listOf(boundary))
        assertAll(false, reactionVerdicts(author), "reaction after the revocation")

        world.grant(author, read or write or react)
        world.clearBoundaries()
        assertAll(true, reactionVerdicts(author), "reaction after the re-grant")
    }

    // ---- archive ----

    @Test
    fun archivedRoomWrite_isHiddenForEveryone_readsStay_andShownAfterTheUnarchive() = runTest {
        open(authorBits = read)
        val seen = seedSubject(author, listOf(root.messageId))
        val archive = standIn(listOf(root.messageId, seen.text, seen.threadText, seen.reaction))
        for (account in listOf(author, world.me)) {
            world.grant(account, read)
            world.revoke(account, AccessBit.WRITE, archive)
            world.revoke(account, AccessBit.REACT, archive)
        }
        val after = seedSubject(author, listOf(archive))
        val observerAfter = world.store(world.text(parents = listOf(archive), body = "needle observer"))

        assertAll(true, textVerdicts(seen), "write before the archive")
        assertAll(false, textVerdicts(after), "write into the archived room")
        assertAll(false, reactionVerdicts(author), "reaction into the archived room")
        assertEquals(false, observerAfter.messageId in idsOf(messages.renderableMessagesInRoom(room, 100)))
        assertEquals(true, root.messageId in idsOf(messages.renderableMessagesInRoom(room, 100)))
        // Reads are untouched: a call into the archived room still lists.
        assertAll(true, callVerdicts(after), "call in the archived room")

        for (account in listOf(author, world.me)) world.grant(account)
        world.clearBoundaries()
        assertAll(true, textVerdicts(after), "write after the unarchive")
        assertEquals(true, observerAfter.messageId in idsOf(messages.renderableMessagesInRoom(room, 100)))
    }

    // ---- bans and invites ----

    @Test
    fun bannedAuthor_rendersInsideTheBanClosure_hiddenOutside_shownAfterTheUnban() = runTest {
        open()
        val inside = seedSubject(author, listOf(root.messageId))
        val ban = standIn(listOf(inside.text, inside.threadText, inside.call, inside.reaction))
        world.remove(author, ban, status = RoomMemberStatus.BANNED)
        assertAll(true, reactionVerdicts(author), "banned author's reaction inside the ban closure")
        val outside = seedSubject(author, listOf(inside.text))
        val after = seedSubject(author, listOf(ban))

        assertAll(true, textVerdicts(inside), "banned author's text inside the ban closure")
        assertAll(true, callVerdicts(inside), "banned author's call inside the ban closure")
        for (s in listOf(outside, after)) {
            assertAll(false, textVerdicts(s), "banned author's text outside the ban closure")
            assertAll(false, callVerdicts(s), "banned author's call outside the ban closure")
        }

        world.join(author)
        world.clearBoundaries()
        assertAll(true, textVerdicts(after), "text after the unban")
        assertAll(true, callVerdicts(after), "call after the unban")
    }

    @Test
    fun invitedNeverMember_neverRenders_andDoesAfterTheJoin() = runTest {
        open(authorStatus = RoomMemberStatus.INVITED, authorBits = 0)
        val s = seedSubject(author, listOf(root.messageId))

        assertAll(false, textVerdicts(s), "invited never-member's text")
        assertAll(false, callVerdicts(s), "invited never-member's call")
        assertAll(false, reactionVerdicts(author), "invited never-member's reaction")

        world.join(author)
        assertAll(true, textVerdicts(s), "text after the join")
        assertAll(true, callVerdicts(s), "call after the join")
    }

    @Test
    fun invitedFormerMember_keepsItsBoundary_insideRendersOutsideHides() = runTest {
        open()
        val inside = seedSubject(author, listOf(root.messageId))
        val removal = standIn(listOf(inside.text, inside.threadText, inside.call, inside.reaction))
        world.remove(author, removal, status = RoomMemberStatus.INVITED)
        val outside = seedSubject(author, listOf(removal))

        assertAll(true, textVerdicts(inside), "re-invited former member's text inside the boundary")
        assertAll(true, callVerdicts(inside), "re-invited former member's call inside the boundary")
        assertAll(false, textVerdicts(outside), "re-invited former member's text outside the boundary")
        assertAll(false, callVerdicts(outside), "re-invited former member's call outside the boundary")
    }

    // ---- pins ----

    @Test
    fun pin_needsOnlyTheFoldVerdictAndTheAuthorsRead() = runTest {
        open(authorBits = read)
        val pin = world.store(world.pin(root.messageId, author, listOf(root.messageId)))
        messages.updateAuthorizationNow(listOf(pin.messageId), MessageAuthorization.VALID)

        assertEquals(
            listOf(root.messageId),
            idsOf(messages.pinnedMessages(room)),
            "pin by a reader without WRITE/REACT/PIN"
        )

        world.grant(author, 0)
        assertEquals(emptyList(), idsOf(messages.pinnedMessages(room)), "pin by an author who never held READ now")
    }
}
