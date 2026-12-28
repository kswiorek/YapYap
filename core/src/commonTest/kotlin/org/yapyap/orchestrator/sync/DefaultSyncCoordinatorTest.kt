package org.yapyap.orchestrator.sync

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.fold.room.PublishedJoin
import org.yapyap.orchestrator.store.PendingSync
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

class DefaultSyncCoordinatorTest {

    private val world = ChatWorld()
    private val localAccount = AccountId("local-account")
    private val remoteAccount = AccountId("remote-account")
    private val roomId = world.room

    private val pipeline = FakeInboundMessagePipeline()
    private val carrier = RecordingMessageCarrier()
    private val clock = FakeClock(epochSeconds(1_000L))
    private val joins = MutableSharedFlow<PublishedJoin>(extraBufferCapacity = 8)
    private val coordinator = DefaultSyncCoordinator(
        pipeline = pipeline,
        roomRepository = world.rooms,
        messageRepository = world.messages,
        pendingSyncRepository = world.pendingSyncs,
        messageCarrier = carrier,
        roomChanges = emptyFlow(),
        publishedJoins = joins,
        identityChanges = emptyFlow(),
        clock = clock,
        orchestratorConfig = MutableStateFlow(OrchestratorConfig()),
    )

    @AfterTest
    fun closeDb() = world.close()

    private fun coordinatorTest(
        members: List<AccountId> = listOf(localAccount, remoteAccount),
        body: suspend TestScope.() -> Unit,
    ) = runTest {
        members.forEach { world.join(it) }
        body()
    }

    private fun TestScope.started() {
        coordinator.start(backgroundScope)
        runCurrent()
    }

    private fun TestScope.ingested(result: IngestResult) {
        pipeline.emit(result)
        runCurrent()
    }

    private fun orphanOf(missing: List<MessageId>, sender: AccountId = remoteAccount): IngestResult.BecameOrphan =
        IngestResult.BecameOrphan(
            payload = textMsg(missing, sender),
            closedGapMissingPrevIds = emptyList(),
            missingPrevIds = missing,
        )

    private fun textMsg(prevIds: List<MessageId> = emptyList(), sender: AccountId = remoteAccount): DagPayload.Text =
        world.text(sender, prevIds)

    private suspend fun syncRow(target: MessageId, room: RoomId = roomId, candidates: List<AccountId> = listOf(remoteAccount)): SyncId {
        val syncId = SyncId(Uuid.random())
        world.pendingSyncs.insertSync(syncId, room, target, candidates)
        return syncId
    }

    private fun syncCount(): Long = world.number("SELECT count(*) FROM pending_syncs")

    private suspend fun syncFor(target: MessageId, room: RoomId = roomId): PendingSync =
        assertNotNull(world.pendingSyncs.findSyncByTarget(room, target))

    private suspend fun candidatesFor(target: MessageId, room: RoomId = roomId): Set<AccountId> =
        syncFor(target, room).candidateAccounts.toSet()

    // ------------------------------------------------------------------
    // requestFrontierSync
    // ------------------------------------------------------------------

    @Test
    fun requestFrontierSync_unknownTips_createsOneSyncPerTip() = coordinatorTest {
        val tips = listOf(MessageId(Uuid.random()), MessageId(Uuid.random()))

        coordinator.requestFrontierSync(roomId, tips)

        assertEquals(2, syncCount())
        for (tip in tips) assertEquals(setOf(localAccount, remoteAccount), candidatesFor(tip))
        // The router is asked to chase each, after the grace period.
        assertEquals(
            tips.map { syncFor(it).syncId to epochSeconds(1_000L + 60L) }.toSet(),
            carrier.startedSyncs.toSet(),
        )
    }

    @Test
    fun requestFrontierSync_knownTip_createsNothing() = coordinatorTest {
        val known = world.store(textMsg())

        coordinator.requestFrontierSync(roomId, listOf(known.messageId))

        assertEquals(0, syncCount())
    }

    @Test
    fun requestFrontierSync_knownOrphanTip_createsNothing() = coordinatorTest {
        // A known tip is either chainable (nothing to do) or a local orphan whose
        // parents our causal holds already chase — no new sync in either case.
        val orphan = world.store(textMsg(listOf(MessageId(Uuid.random()))), orphaned = true)

        coordinator.requestFrontierSync(roomId, listOf(orphan.messageId))

        assertEquals(0, syncCount())
    }

    @Test
    fun requestFrontierSync_duplicateTip_doesNotDuplicate() = coordinatorTest {
        val tip = MessageId(Uuid.random())
        syncRow(tip)

        coordinator.requestFrontierSync(roomId, listOf(tip))

        assertEquals(1, syncCount())
    }

    @Test
    fun requestFrontierSync_withCandidates_addsThemToFiledAndExistingRows() = coordinatorTest {
        val holder = AccountId("holder-account")
        val later = AccountId("later-account")
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(tip), candidates = setOf(holder))
        assertEquals(setOf(localAccount, remoteAccount, holder), candidatesFor(tip))

        // A repeat re-triggers the same row and still accumulates (insert-if-absent).
        coordinator.requestFrontierSync(roomId, listOf(tip), candidates = setOf(holder, later))
        assertEquals(1, syncCount())
        assertEquals(setOf(localAccount, remoteAccount, holder, later), candidatesFor(tip))
    }

    @Test
    fun requestFrontierSync_noSenderWithCandidates_mintsRowsForUnheldTipsOnlyAfterTheGrace() = coordinatorTest {
        val holder = AccountId("holder-account")
        val held = world.store(textMsg())
        val unheld = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(held.messageId, unheld), null, setOf(holder))

        assertEquals(1, syncCount())
        assertEquals(setOf(localAccount, remoteAccount, holder), candidatesFor(unheld))
        assertEquals(listOf(syncFor(unheld).syncId to epochSeconds(1_000L + 60L)), carrier.startedSyncs)
    }

    @Test
    fun requestFrontierSync_candidatesInUnknownRoom_mintRowWithoutSender() = coordinatorTest {
        val unknownRoom = RoomId(Uuid.random())
        val holder = AccountId("holder-account")
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(unknownRoom, listOf(tip), candidates = setOf(holder))

        assertEquals(setOf(holder), candidatesFor(tip, unknownRoom))
    }

    @Test
    fun requestFrontierSync_multipleMembers_allMembersAreCandidates() = coordinatorTest(
        members = listOf(localAccount, remoteAccount, AccountId("third-account")),
    ) {
        // Own devices are valid sync candidates: the local account stays in.
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(tip))

        assertEquals(setOf(localAccount, remoteAccount, AccountId("third-account")), candidatesFor(tip))
    }

    @Test
    fun requestFrontierSync_removedMember_isNotACandidate() = coordinatorTest {
        // Access read: REMOVED rows never resolve sync (docs/modules/room events.md §5).
        world.rooms.removeMember(roomId, remoteAccount)
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(tip))

        assertEquals(setOf(localAccount), candidatesFor(tip))
        // The row itself is retained (removal-boundary source) — only candidacy is cut.
        assertEquals(RoomMemberStatus.REMOVED, world.rooms.memberRowOf(roomId, remoteAccount)?.status)
    }

    // ------------------------------------------------------------------
    // processBecameOrphan (driven via pipeline)
    // ------------------------------------------------------------------

    @Test
    fun becameOrphan_eachMissingParentGetsSyncRow() = coordinatorTest {
        started()
        val missing1 = MessageId(Uuid.random())
        val missing2 = MessageId(Uuid.random())

        ingested(orphanOf(listOf(missing1, missing2)))

        assertEquals(2, syncCount())
        syncFor(missing1)
        syncFor(missing2)
    }

    @Test
    fun publishedJoin_parentsNotHeld_filesFrontierSyncRowsWithTheJoinsCandidates() = coordinatorTest {
        started()
        val holder = AccountId("holder-account")
        val parents = listOf(MessageId(Uuid.random()), MessageId(Uuid.random()))

        joins.emit(PublishedJoin(roomId, parents, setOf(holder)))
        runCurrent()

        assertEquals(2, syncCount())
        for (parent in parents) assertTrue(holder in candidatesFor(parent))
    }

    @Test
    fun becameOrphan_sharedMissingParent_collapsesToOneRow() = coordinatorTest {
        started()
        val shared = MessageId(Uuid.random())
        val other = MessageId(Uuid.random())

        ingested(orphanOf(listOf(shared)))
        ingested(orphanOf(listOf(shared, other)))

        assertEquals(2, syncCount())
        syncFor(shared)
        syncFor(other)
    }

    @Test
    fun becameOrphan_existingSyncForTarget_noDuplicate() = coordinatorTest {
        val missing = MessageId(Uuid.random())
        syncRow(missing)
        started()

        ingested(orphanOf(listOf(missing)))

        assertEquals(1, syncCount())
    }

    // ------------------------------------------------------------------
    // processInserted (driven via pipeline)
    // ------------------------------------------------------------------

    @Test
    fun inserted_targetArrives_deletesSync() = coordinatorTest {
        val target = textMsg()
        val other = textMsg()
        val targetSync = syncRow(target.messageId)
        syncRow(other.messageId)
        started()

        ingested(IngestResult.Inserted(payload = target))

        assertEquals(1, syncCount())
        syncFor(other.messageId)
        assertEquals(listOf(targetSync), carrier.endedSyncs)
        assertTrue(carrier.hurriedSyncs.isEmpty(), "it was pushed, so the other one may still be")
    }

    // ------------------------------------------------------------------
    // The next page of a long history
    // ------------------------------------------------------------------

    @Test
    fun inserted_targetWasAskedFor_asksForWhatItsRoomStillMissesAtOnce() = coordinatorTest {
        val target = textMsg()
        val nextPage = MessageId(Uuid.random())
        carrier.askedSyncs += syncRow(target.messageId)
        val elsewhere = syncRow(MessageId(Uuid.random()), room = RoomId.GLOBAL)
        started()

        ingested(orphanOf(listOf(nextPage)))
        assertTrue(carrier.hurriedSyncs.isEmpty(), "the rest of the page is still on its way")
        ingested(IngestResult.Inserted(payload = target))

        assertEquals(listOf(syncFor(nextPage).syncId), carrier.hurriedSyncs)
        assertTrue(elsewhere !in carrier.hurriedSyncs)
    }

    @Test
    fun becameOrphan_targetWasAskedFor_asksForItsParentsAtOnce() = coordinatorTest {
        val parent = MessageId(Uuid.random())
        val orphan = orphanOf(listOf(parent))
        carrier.askedSyncs += syncRow(orphan.payload.messageId)
        started()

        ingested(orphan)

        assertEquals(listOf(syncFor(parent).syncId), carrier.hurriedSyncs)
    }

    @Test
    fun requestFrontierSync_atOnce_hurriesTheTipsAndWhatTheRoomAlreadyMisses() = coordinatorTest {
        val earlier = syncRow(MessageId(Uuid.random()))
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(tip), atOnce = true)

        assertEquals(setOf(earlier, syncFor(tip).syncId), carrier.hurriedSyncs.toSet())
    }

    // ------------------------------------------------------------------
    // Ping threading: sender candidates (docs/modules/room events.md §6)
    // ------------------------------------------------------------------

    @Test
    fun requestFrontierSync_unknownRoom_withSender_createsRowWithSenderAsCandidate() = coordinatorTest {
        // A device added to an account knows the account's rooms only from the frontiers its other devices ping.
        val unknownRoom = RoomId(Uuid.random())
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(unknownRoom, listOf(tip), senderAccount = remoteAccount)

        assertEquals(RoomType.UNKNOWN, assertNotNull(world.rooms.roomOf(unknownRoom)).type)
        assertEquals(1, syncCount())
        assertEquals(setOf(remoteAccount), candidatesFor(tip, unknownRoom))
    }

    @Test
    fun requestFrontierSync_unknownRoom_nullSender_skipsRow() = coordinatorTest {
        // Unknown room + unresolvable sender: a row could never be sent, so
        // minting it would only grow unbounded state. A later ping re-triggers
        // once identity lands.
        val unknownRoom = RoomId(Uuid.random())

        coordinator.requestFrontierSync(unknownRoom, listOf(MessageId(Uuid.random())), senderAccount = null)

        assertEquals(0, syncCount())
        assertNull(world.rooms.roomOf(unknownRoom), "a row that could never be sent leaves no placeholder either")
    }

    @Test
    fun requestFrontierSync_knownRoom_withSender_unionsMembersAndSender() = coordinatorTest {
        val pinger = AccountId("pinger-account")
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(tip), senderAccount = pinger)

        assertEquals(setOf(localAccount, remoteAccount, pinger), candidatesFor(tip))
    }

    @Test
    fun requestFrontierSync_existingRow_appendsSenderAndDedupes() = coordinatorTest {
        // Universal accumulation: the ping sender is always a candidate for
        // the rows its signal re-triggers — insert-if-absent, so repeat pings
        // and multi-device senders of one account dedup naturally.
        val tip = MessageId(Uuid.random())
        val pinger = AccountId("pinger-account")
        coordinator.requestFrontierSync(roomId, listOf(tip))

        coordinator.requestFrontierSync(roomId, listOf(tip), senderAccount = pinger)
        coordinator.requestFrontierSync(roomId, listOf(tip), senderAccount = pinger)

        assertEquals(1, syncCount())
        assertEquals(
            listOf(localAccount, remoteAccount, pinger).sortedBy { it.id },
            syncFor(tip).candidateAccounts.sortedBy { it.id },
        )
    }

    @Test
    fun requestFrontierSync_knownRoom_placeholderRowWhenAllRemoved() = coordinatorTest {
        // Known room, no ACTIVE members, no sender: still mint the row as a
        // placeholder — the membership refresh revives it if candidacy
        // returns, and nothing else would ever chase this gap.
        world.rooms.removeMember(roomId, remoteAccount)
        world.rooms.removeMember(roomId, localAccount)
        val tip = MessageId(Uuid.random())

        coordinator.requestFrontierSync(roomId, listOf(tip), senderAccount = null)

        assertEquals(emptySet(), candidatesFor(tip))
    }

    // ------------------------------------------------------------------
    // Message path: author candidates (docs/modules/room events.md §6)
    // ------------------------------------------------------------------

    @Test
    fun becameOrphan_authorAppendedToCandidates() = coordinatorTest {
        // The orphan's author appended on their chainable frontier, so they
        // hold the full ancestry — the one identity guaranteed to hold what
        // the rows chase.
        val author = AccountId("author-account")
        started()
        val missing = MessageId(Uuid.random())

        ingested(orphanOf(listOf(missing), sender = author))

        assertEquals(setOf(localAccount, remoteAccount, author), candidatesFor(missing))
    }

    @Test
    fun becameOrphan_existingRow_appendsAuthor() = coordinatorTest {
        val author = AccountId("author-account")
        val missing = MessageId(Uuid.random())
        // Seeded after start: start's boot sweep appends the room's members to existing rows.
        started()
        syncRow(missing)

        ingested(orphanOf(listOf(missing), sender = author))

        assertEquals(1, syncCount())
        assertEquals(setOf(remoteAccount, author), candidatesFor(missing))
    }

    // ------------------------------------------------------------------
    // Membership refresh (docs/modules/room events.md §6)
    // ------------------------------------------------------------------

    @Test
    fun refreshCandidatesFor_appendsCurrentMembersAndPreservesOthers() = coordinatorTest {
        val tip = MessageId(Uuid.random())
        val pinger = AccountId("pinger-account")
        coordinator.requestFrontierSync(roomId, listOf(tip), senderAccount = pinger)
        // A new member joins after the row was minted.
        val newMember = world.join(AccountId("new-member"))

        coordinator.refreshCandidatesFor(roomId)

        // The new member is appended; the ping sender another trigger contributed survives (never replaced).
        assertEquals(setOf(localAccount, remoteAccount, pinger, newMember), candidatesFor(tip))
    }

    @Test
    fun refreshCandidatesFor_unknownRoom_isNoOp() = coordinatorTest {
        // A placeholder room: a row, no members.
        val unknownRoom = world.addRoom(RoomType.UNKNOWN)
        val tip = MessageId(Uuid.random())
        syncRow(tip, unknownRoom)

        coordinator.refreshCandidatesFor(unknownRoom)

        assertEquals(setOf(remoteAccount), candidatesFor(tip, unknownRoom))
    }

    @Test
    fun refreshCandidatesFor_globalRoom_appendsGlobalMembers() = coordinatorTest {
        val tip = MessageId(Uuid.random())
        syncRow(tip, RoomId.GLOBAL, candidates = emptyList())
        world.join(remoteAccount, RoomId.GLOBAL)

        coordinator.refreshCandidatesFor(RoomId.GLOBAL)

        assertEquals(setOf(remoteAccount), candidatesFor(tip, RoomId.GLOBAL))
    }

    // ------------------------------------------------------------------
    // Ping-driven follow-ups
    // ------------------------------------------------------------------

    @Test
    fun requestFrontierSync_fromKnownSender_reopensOnlyThatRoomsSyncs() = coordinatorTest {
        val inRoom = syncRow(MessageId(Uuid.random()))
        syncRow(MessageId(Uuid.random()), world.addRoom())

        // The ping is the sender's assertion that its projection has us in the room,
        // contradicting any earlier decline; whether that reopens anything is the router's call.
        coordinator.requestFrontierSync(roomId, emptyList(), remoteAccount)

        assertEquals(listOf(inRoom to remoteAccount), carrier.reopenedSyncs)
    }

    @Test
    fun requestFrontierSync_fromUnknownSender_reopensNothing() = coordinatorTest {
        syncRow(MessageId(Uuid.random()))

        coordinator.requestFrontierSync(roomId, emptyList(), senderAccount = null)

        assertTrue(carrier.reopenedSyncs.isEmpty())
    }

    @Test
    fun requestFrontierSync_fromRemovedSender_rePushesTheRemovalNode_rateLimited() = coordinatorTest {
        val removal = world.store(textMsg(sender = localAccount))
        world.join(remoteAccount, status = RoomMemberStatus.REMOVED, mask = 0, removalNode = removal.messageId)
        fun pushed() = carrier.sent.map { it.target to it.payload.messageId }

        coordinator.requestFrontierSync(roomId, emptyList(), remoteAccount)
        coordinator.requestFrontierSync(roomId, emptyList(), remoteAccount)
        assertEquals(listOf(remoteAccount to removal.messageId), pushed(), "once per backoff window")

        clock.advanceBy(1.hours)
        coordinator.requestFrontierSync(roomId, emptyList(), remoteAccount)
        assertEquals(2, pushed().size, "again after the window")
    }

    @Test
    fun requestFrontierSync_fromBlockedAccountOfADirectRoom_rePushesNothing() = coordinatorTest {
        val direct = world.addRoom(RoomType.DIRECT)
        val block = world.store(world.text(localAccount, room = direct))
        world.join(remoteAccount, direct, status = RoomMemberStatus.REMOVED, mask = 0, removalNode = block.messageId)

        coordinator.requestFrontierSync(direct, emptyList(), remoteAccount)
        clock.advanceBy(1.hours)
        coordinator.requestFrontierSync(direct, emptyList(), remoteAccount)

        assertTrue(carrier.sent.isEmpty())
    }

    @Test
    fun requestFrontierSync_fromActiveSender_rePushesNothing() = coordinatorTest {
        coordinator.requestFrontierSync(roomId, emptyList(), remoteAccount)

        assertTrue(carrier.sent.isEmpty())
    }

    @Test
    fun start_handsEveryExistingSyncToTheRouter() = coordinatorTest {
        val existing = syncRow(MessageId(Uuid.random()))

        started()

        assertEquals(listOf(existing), carrier.startedSyncs.map { it.first })
    }
}
