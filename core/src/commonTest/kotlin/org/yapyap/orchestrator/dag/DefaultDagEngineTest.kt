package org.yapyap.orchestrator.dag

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeRejectingSignatureProvider
import org.yapyap.testfixtures.FakeUnknownAuthorSignatureProvider
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultDagEngineTest {

    private val confirmation = FakeLocalConfirmation()
    private val dag = DagHarness(identityReader = confirmation)
    private val dagEngine = dag.engine
    private val clock = dag.clock
    private val testAccount = dag.localAccount
    private val remoteAccount = dag.remoteAccount
    private val remoteDeviceId = dag.remoteDevice
    private val roomId = dag.room

    @AfterTest
    fun closeDb() = dag.close()

    @Test
    fun append_emptyRoom_assignsEmptyPrevIds() = runTest {
        val payload = dagEngine.append(roomId, MessageDraft.Text("first"))

        assertEquals(emptyList(), payload.prevIds)
        assertEquals(roomId, payload.roomId)
        assertEquals(testAccount, payload.senderAccountId)
        assertEquals("first", (payload as DagPayload.Text).text)
        assertEquals(clock.now(), payload.createdAt)
        assertFalse(dag.stored(payload.messageId)!!.isOrphaned)
    }

    @Test
    fun append_chainsOffRoomFrontier() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        clock.advanceBy(1L.seconds)
        val second = dagEngine.append(roomId, MessageDraft.Text("second"))
        val third = dagEngine.append(roomId, MessageDraft.Text("third"))

        assertEquals(listOf(first.messageId), second.prevIds)
        assertEquals(listOf(second.messageId), third.prevIds)
    }

    @Test
    fun append_parkedFrontier_throwsFrontierUnavailable_andWritesNothing() = runTest {
        val orphan = dag.text(roomId, listOf(MessageId(Uuid.random())), "waiting for prev")
        assertTrue(dagEngine.ingest(orphan) is IngestResult.BecameOrphan)
        assertEquals(1, dag.storedCount())

        val failure = assertFailsWith<DagException.FrontierUnavailable> {
            dagEngine.append(roomId, MessageDraft.Text("blocked"))
        }
        assertEquals(roomId, failure.roomId)
        assertEquals(1, dag.storedCount())
    }

    @Test
    fun append_rejectedOnlyRoom_throwsFrontierUnavailable() = runTest {
        store(dag.text(roomId, emptyList(), "forged"), VerificationState.REJECTED)

        assertFailsWith<DagException.FrontierUnavailable> {
            dagEngine.append(roomId, MessageDraft.Text("blocked"))
        }
        assertEquals(1, dag.storedCount())
    }

    @Test
    fun append_afterGapCloses_chainsOffRecoveredFrontier() = runTest {
        // Bootstrap from nothing: the missing parent must be a valid genesis —
        // a remote Text root is REJECTED and quarantines its children.
        val crypto = DefaultCryptoProvider()
        val genesisId = MessageId(Uuid.random())
        // createGenesis returns unsigned; the fake provider accepts any signature.
        val genesis = RoomIds.createGenesis(
            crypto = crypto,
            genesisMessageId = genesisId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            createdAt = clock.now(),
            event = RoomEventPayload.RoomCreated(
                initialMemberIds = listOf(remoteAccount),
                roomName = "test-room",
                roomType = RoomType.TEXT_CHANNEL,
                spaceId = null,
            ),
        ).withSignature(byteArrayOf(0x01, 0x02, 0x03))
        val genesisRoom = genesis.roomId
        val orphan = dag.text(genesisRoom, listOf(genesisId), "waiting for prev")
        assertTrue(dagEngine.ingest(orphan) is IngestResult.BecameOrphan)
        assertFailsWith<DagException.FrontierUnavailable> {
            dagEngine.append(genesisRoom, MessageDraft.Text("blocked"))
        }

        assertTrue(dagEngine.ingest(genesis) is IngestResult.Inserted)

        val appended = dagEngine.append(genesisRoom, MessageDraft.Text("unblocked"))
        assertEquals(listOf(orphan.messageId), appended.prevIds)
    }

    @Test
    fun ingest_newMessageWithExistingPrev_returnsInserted_noGaps() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))

        val remotePayload = dag.text(roomId, listOf(first.messageId), "from remote")

        val result = dagEngine.ingest(remotePayload)

        assertTrue(result is IngestResult.Inserted)
        assertEquals(remotePayload, result.payload)
        assertTrue(result.closedGapMissingPrevIds.isEmpty())
        assertFalse(dag.stored(remotePayload.messageId)!!.isOrphaned)
    }

    @Test
    fun ingest_duplicateMessage_isDeduped_noNewRow() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        assertEquals(1, dag.storedCount())

        // Ingesting an appended message is a dedup case.
        val result = dagEngine.ingest(first)
        assertNull(result)
        // No new row inserted.
        assertEquals(1, dag.storedCount())
    }

    @Test
    fun ingest_missingPrev_returnsBecameOrphan_andCreatesGap() = runTest {
        val prevUuid = MessageId(Uuid.random())
        val msgUuid = MessageId(Uuid.random())
        val remotePayload = dag.text(roomId, listOf(prevUuid), "i am orphaned", id = msgUuid)

        val result = dagEngine.ingest(remotePayload)

        assertTrue(result is IngestResult.BecameOrphan)
        assertEquals(listOf(prevUuid), result.missingPrevIds)
        assertEquals(emptyList(), result.closedGapMissingPrevIds)
        assertTrue(dag.stored(remotePayload.messageId)!!.isOrphaned)

        val gaps = dag.causalHolds.findByRoom(roomId)
        assertEquals(1, gaps.size)
        assertEquals(prevUuid, gaps[0].missingPrevId)
        assertEquals(msgUuid, gaps[0].orphanedMessageId)
    }

    @Test
    fun ingest_closesMultipleGapsWaitingOnSameMessage() = runTest {
        val prevUuid = MessageId(Uuid.random())
        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())
        // Two orphans, both waiting for "missing-prev-id".
        val orphan1 = dag.text(roomId, listOf(prevUuid), "a", id = msg1Uuid).copy(createdAt = epochSeconds(10L))
        val orphan2 = dag.text(roomId, listOf(prevUuid), "b", id = msg2Uuid).copy(createdAt = epochSeconds(11L))
        dagEngine.ingest(orphan1)
        dagEngine.ingest(orphan2)
        assertEquals(2, dag.causalHolds.findByRoom(roomId).size)
        assertTrue(dag.stored(orphan1.messageId)!!.isOrphaned)

        val missing = dag.text(roomId, emptyList(), "the prev", id = prevUuid).copy(createdAt = epochSeconds(9L))
        val result = dagEngine.ingest(missing)

        assertTrue(result is IngestResult.Inserted)
        assertEquals(2, result.closedGapMissingPrevIds.size)
        assertTrue(result.closedGapMissingPrevIds.all { it == prevUuid })

        assertEquals(0, dag.causalHolds.findByRoom(roomId).size)
        assertFalse(dag.stored(orphan1.messageId)!!.isOrphaned)
        assertFalse(dag.stored(orphan2.messageId)!!.isOrphaned)
    }

    @Test
    fun openGaps_byRoom_filtersToRoom() = runTest {
        val prev1Uuid = MessageId(Uuid.random())
        val prev2Uuid = MessageId(Uuid.random())
        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())
        // Orphan in roomId.
        val orphan1 = dag.text(roomId, listOf(prev1Uuid), "x", id = msg1Uuid).copy(createdAt = epochSeconds(0L))
        dagEngine.ingest(orphan1)

        // Orphan in a second room.
        val otherRoom = RoomId(Uuid.random())
        val orphan2 = dag.text(otherRoom, listOf(prev2Uuid), "y", id = msg2Uuid).copy(createdAt = epochSeconds(0L))
        dagEngine.ingest(orphan2)

        val gapsInRoom = dag.causalHolds.findByRoom(roomId)
        assertEquals(1, gapsInRoom.size)
        assertEquals(msg1Uuid, gapsInRoom[0].orphanedMessageId)

        val gapsInOther = dag.causalHolds.findByRoom(otherRoom)
        assertEquals(1, gapsInOther.size)
        assertEquals(msg2Uuid, gapsInOther[0].orphanedMessageId)

        val allGaps = dag.causalHolds.findAll()
        assertEquals(2, allGaps.size)
    }

    @Test
    fun append_globalEventDraft_buildsGlobalEventPayload() = runTest {
        val event = GlobalEventPayload.RemoveDevice(targetDeviceId = remoteDeviceId)
        val payload = dagEngine.append(roomId, MessageDraft.GlobalEvent(event))

        assertTrue(payload is DagPayload.GlobalEvent)
        assertEquals(RoomId.GLOBAL, payload.roomId)
        assertContentEquals(event.encode(), payload.eventBytes)
        assertEquals(event, payload.decodeEvent())
    }

    @Test
    fun ingest_invalidSignature_storesMessageAsRejected() = runTest {
        val msgUuid = MessageId(Uuid.random())
        val remotePayload = dag.text(roomId, listOf(MessageId(Uuid.random())), "should be rejected", id = msgUuid)

        // Replace with a rejecting signature provider
        val rejectingEngine = dag.engine(FakeRejectingSignatureProvider())

        val result = rejectingEngine.ingest(remotePayload)

        // A message that fails authorship verification is still stored (so the DAG structure is
        // preserved and sync loops are avoided) but is marked REJECTED.
        val ingested = result as IngestResult.BecameOrphan
        assertEquals(VerificationState.REJECTED, ingested.verificationState)

        val stored = dag.stored(msgUuid)
        assertNotNull(stored)
        assertEquals(VerificationState.REJECTED, stored.verificationState)
    }

    @Test
    fun ingest_receivedNode_verifiesOverReceivedBytesNotReEncoding() = runTest {
        val original = dag.text(roomId, listOf(MessageId(Uuid.random()))).copy(
            replyTo = MessageId(Uuid.random()),
            threadRoot = MessageId(Uuid.random()),
            threadName = "~~~",
        )
        // Invalid UTF-8 in the thread name: the current codec would write it back differently.
        val received = original.encode()
        val nameAt = (0..received.size - 3).first { received[it] == '~'.code.toByte() && received[it + 1] == received[it] }
        repeat(3) { received[nameAt + it] = 0xFF.toByte() }
        val recording = RecordingSignatureProvider()
        val recordingEngine = dag.engine(recording)
        val decoded = DagPayload.decode(received)

        recordingEngine.ingest(decoded)

        val signatureField = ByteWriter(16).also { it.writeNullableByteArray(decoded.authorSignature) }.toByteArray().size
        assertContentEquals(received.copyOfRange(0, received.size - signatureField), recording.signedBytes.single())
        assertFalse(recording.signedBytes.single().contentEquals((decoded as DagPayload.Text).copy().encodeForAuthorSigning()))
        assertContentEquals(received, dag.stored(decoded.messageId)!!.payload.encode())
    }

    @Test
    fun ingest_opaqueNode_isStoredVerifiedAndChainableLikeText() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val newerWriter = dag.text(roomId, listOf(first.messageId), "unused")
        val received = newerWriter.encodeNode(bodyVersion = 2, body = byteArrayOf(9, 8, 7))
        val recording = RecordingSignatureProvider()
        val recordingEngine = dag.engine(recording)
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = recordingEngine.ingest(decoded)

        assertTrue(result is IngestResult.Inserted)
        assertEquals(VerificationState.VERIFIED, result.verificationState)
        val stored = dag.stored(decoded.messageId)!!
        assertEquals(VerificationState.VERIFIED, stored.verificationState)
        assertFalse(stored.isOrphaned)
        assertIs<DagPayload.Opaque>(stored.payload)
        assertContentEquals(received, stored.payload.encode())
        val signatureField = ByteWriter(16).also { it.writeNullableByteArray(decoded.authorSignature) }.toByteArray().size
        assertContentEquals(received.copyOfRange(0, received.size - signatureField), recording.signedBytes.single())
        // It is on the chainable frontier: the next local message builds on it.
        assertEquals(listOf(decoded.messageId), dagEngine.append(roomId, MessageDraft.Text("next")).prevIds)
    }

    @Test
    fun append_setsAuthorDeviceIdAndSignature() = runTest {
        val payload = dagEngine.append(roomId, MessageDraft.Text("hello"))

        assertEquals(dag.localDevice, payload.authorDeviceId)
        assertContentEquals(DagHarness.SIGNATURE, payload.authorSignature)
    }

    @Test
    fun reverifyPendingFor_knownAuthor_transitionsPendingToVerified() = runTest {
        val payload = dag.text(roomId, listOf(MessageId(Uuid.random())), "pending")
        store(payload, VerificationState.PENDING)

        val results = dagEngine.reverifyPendingFor(remoteDeviceId)

        val resolved = results.single()
        assertEquals(payload.messageId, resolved.messageId)
        assertEquals(VerificationState.PENDING, resolved.fromState)
        assertEquals(VerificationState.VERIFIED, resolved.toState)
        assertEquals(VerificationState.VERIFIED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun reverifyPendingFor_unknownAuthor_keepsPending_emitsNothing() = runTest {
        val unknownEngine = dag.engine(FakeUnknownAuthorSignatureProvider())
        val payload = dag.text(roomId, listOf(MessageId(Uuid.random())), "pending")
        store(payload, VerificationState.PENDING)

        val results = unknownEngine.reverifyPendingFor(remoteDeviceId)

        assertTrue(results.isEmpty())
        assertEquals(VerificationState.PENDING, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun reverifyPendingFor_roomEvent_transitionsPendingToVerified() = runTest {
        // Regression (docs/modules/room events.md §9): the reverify hooks cover
        // RoomEvent uniformly with Text — unchanged behavior, and the room
        // projector writes no verdicts (no reverify ping-pong).
        val payload = dag.roomEvent(roomId, listOf(MessageId(Uuid.random())), RoomEventPayload.MemberAdd(remoteAccount).encode())
        store(payload, VerificationState.PENDING)

        val results = dagEngine.reverifyPendingFor(remoteDeviceId)

        val resolved = results.single()
        assertEquals(payload.messageId, resolved.messageId)
        assertEquals(VerificationState.PENDING, resolved.fromState)
        assertEquals(VerificationState.VERIFIED, resolved.toState)
        assertEquals(VerificationState.VERIFIED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun reverifyAllPending_noPending_returnsEmpty() = runTest {
        assertTrue(dagEngine.reverifyAllPending().isEmpty())
    }

    private fun roomEventNode(
        prevIds: List<MessageId>,
        eventBytes: ByteArray = RoomEventPayload.MemberAdd(remoteAccount).encode(),
    ) = dag.roomEvent(roomId, prevIds, eventBytes)

    private fun remoteText(prevIds: List<MessageId>) = dag.text(roomId, prevIds, "child")

    private suspend fun store(payload: DagPayload, state: VerificationState) {
        dag.messages.insert(payload, isOrphaned = false, ancestryComplete = true, verificationState = state)
    }

    @Test
    fun ingest_roomEventOfUnknownKind_storesAsUnsupported() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val payload = roomEventNode(listOf(first.messageId), eventBytes = byteArrayOf(0x7F, 1, 2))

        val result = dagEngine.ingest(payload)

        assertEquals(VerificationState.UNSUPPORTED, (result as IngestResult.Inserted).verificationState)
        assertEquals(VerificationState.UNSUPPORTED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventWithUnknownBodyVersion_storesAsUnsupported() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val received = roomEventNode(listOf(first.messageId)).encodeNode(bodyVersion = 2, body = byteArrayOf(9, 8, 7))
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = dagEngine.ingest(decoded)

        assertEquals(VerificationState.UNSUPPORTED, (result as IngestResult.Inserted).verificationState)
        assertEquals(VerificationState.UNSUPPORTED, dag.stored(decoded.messageId)!!.verificationState)
    }

    @Test
    fun ingest_nodeOfUnknownType_storesAsUnsupported() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val received = remoteText(listOf(first.messageId)).encode().also { it[2] = 0x7F }
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = dagEngine.ingest(decoded)

        assertEquals(VerificationState.UNSUPPORTED, (result as IngestResult.Inserted).verificationState)
        assertEquals(VerificationState.UNSUPPORTED, dag.stored(decoded.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventOfUnknownKindWithInvalidSignature_isRejected() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val payload = roomEventNode(listOf(first.messageId), eventBytes = byteArrayOf(0x7F, 1, 2))

        val result = dag.engine(FakeRejectingSignatureProvider()).ingest(payload)

        assertEquals(VerificationState.REJECTED, (result as IngestResult.Inserted).verificationState)
        assertEquals(VerificationState.REJECTED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventOfUnknownKindWithUnknownAuthor_isPending() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val payload = roomEventNode(listOf(first.messageId), eventBytes = byteArrayOf(0x7F, 1, 2))

        val result = dag.engine(FakeUnknownAuthorSignatureProvider()).ingest(payload)

        assertEquals(VerificationState.PENDING, (result as IngestResult.Inserted).verificationState)
    }

    @Test
    fun ingest_roomEventWithUnknownBodyVersionAndInvalidSignature_isRejected() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val received = roomEventNode(listOf(first.messageId)).encodeNode(bodyVersion = 2, body = byteArrayOf(9, 8, 7))
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = dag.engine(FakeRejectingSignatureProvider()).ingest(decoded)

        assertEquals(VerificationState.REJECTED, (result as IngestResult.Inserted).verificationState)
    }

    @Test
    fun ingest_opaqueGlobalEventInARoom_isJudgedByAuthorshipOnly() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val global = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            prevIds = listOf(first.messageId),
            createdAt = clock.now(),
            eventBytes = byteArrayOf(0x7F),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        val received = global.encodeNode(bodyVersion = 2, body = byteArrayOf(9), inRoom = roomId)
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = dagEngine.ingest(decoded)

        assertEquals(VerificationState.VERIFIED, (result as IngestResult.Inserted).verificationState)
    }

    @Test
    fun ingest_opaqueTextWithUnknownBodyVersion_isVerified() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val received = remoteText(listOf(first.messageId)).encodeNode(bodyVersion = 2, body = byteArrayOf(9))
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = dagEngine.ingest(decoded)

        assertEquals(VerificationState.VERIFIED, (result as IngestResult.Inserted).verificationState)
    }

    @Test
    fun ingest_roomEventOfKnownKindWithMalformedBody_storesAsRejected() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val payload = roomEventNode(listOf(first.messageId), eventBytes = byteArrayOf(0x02))

        val result = dagEngine.ingest(payload)

        assertEquals(VerificationState.REJECTED, (result as IngestResult.Inserted).verificationState)
    }

    @Test
    fun ingest_childOfUnsupportedNode_isVerifiedButNotChainable_andMintsNoGap() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val unsupported = roomEventNode(listOf(first.messageId), eventBytes = byteArrayOf(0x7F))
        dagEngine.ingest(unsupported)
        val child = remoteText(listOf(unsupported.messageId))

        val result = dagEngine.ingest(child)

        assertIs<IngestResult.Inserted>(result)
        val stored = dag.stored(child.messageId)!!
        assertEquals(VerificationState.VERIFIED, stored.verificationState)
        assertFalse(stored.ancestryComplete)
        assertFalse(stored.isOrphaned)
        assertEquals(listOf(first.messageId), dag.messages.findRoomFrontier(roomId).map { it.payload.messageId })
        assertTrue(dag.causalHolds.findAll().isEmpty())
    }

    @Test
    fun reverifyAllUnsupported_nodeNowReadable_becomesVerifiedAndReleasesDescendants() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val readable = roomEventNode(listOf(first.messageId))
        store(readable, VerificationState.UNSUPPORTED)
        val child = remoteText(listOf(readable.messageId))
        dagEngine.ingest(child)
        assertFalse(dag.stored(child.messageId)!!.ancestryComplete)
        val emitted = mutableListOf<VerificationStateChange>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            dagEngine.verificationStateChanges.collect { emitted.add(it) }
        }

        val changes = dagEngine.reverifyAllUnsupported()

        val change = changes.single()
        assertEquals(readable.messageId, change.messageId)
        assertEquals(VerificationState.UNSUPPORTED, change.fromState)
        assertEquals(VerificationState.VERIFIED, change.toState)
        assertEquals(changes, emitted)
        assertEquals(VerificationState.VERIFIED, dag.stored(readable.messageId)!!.verificationState)
        assertTrue(dag.stored(child.messageId)!!.ancestryComplete)
        assertEquals(listOf(child.messageId), dag.messages.findRoomFrontier(roomId).map { it.payload.messageId })
    }

    @Test
    fun reverifyPendingFor_parentBecomesVerified_releasesChildren() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val parent = remoteText(listOf(first.messageId))
        store(parent, VerificationState.PENDING)
        val child = remoteText(listOf(parent.messageId))
        dagEngine.ingest(child)
        assertFalse(dag.stored(child.messageId)!!.ancestryComplete)

        dagEngine.reverifyPendingFor(remoteDeviceId)

        assertEquals(VerificationState.VERIFIED, dag.stored(parent.messageId)!!.verificationState)
        assertTrue(dag.stored(child.messageId)!!.ancestryComplete)
        assertEquals(listOf(child.messageId), dag.messages.findRoomFrontier(roomId).map { it.payload.messageId })
    }

    @Test
    fun reverifyAllUnsupported_globalRow_isLeftUntouched() = runTest {
        val global = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            prevIds = emptyList(),
            createdAt = clock.now(),
            eventBytes = byteArrayOf(0x7F),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        store(global, VerificationState.UNSUPPORTED)

        val changes = dagEngine.reverifyAllUnsupported()

        assertTrue(changes.isEmpty())
        assertEquals(VerificationState.UNSUPPORTED, dag.stored(global.messageId)!!.verificationState)
    }

    @Test
    fun reverifyAllUnsupported_stillUnreadable_staysUnsupportedAndEmitsNothing() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val unreadable = roomEventNode(listOf(first.messageId), eventBytes = byteArrayOf(0x7F))
        store(unreadable, VerificationState.UNSUPPORTED)
        val emitted = mutableListOf<VerificationStateChange>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            dagEngine.verificationStateChanges.collect { emitted.add(it) }
        }

        val changes = dagEngine.reverifyAllUnsupported()

        assertTrue(changes.isEmpty())
        assertTrue(emitted.isEmpty())
        assertEquals(VerificationState.UNSUPPORTED, dag.stored(unreadable.messageId)!!.verificationState)
    }

    @Test
    fun ingest_textWithEmptyPrevIdsInChatRoom_storesAsRejected() = runTest {
        val payload = dag.text(roomId, emptyList(), "forged genesis")

        val result = dagEngine.ingest(payload)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventNonGenesisWithEmptyPrevIds_storesAsRejected() = runTest {
        val payload = dag.roomEvent(roomId, emptyList(), RoomEventPayload.MemberAdd(remoteAccount).encode())

        val result = dagEngine.ingest(payload)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventUndecodableBytes_storesAsRejected() = runTest {
        val payload = dag.roomEvent(roomId, emptyList(), byteArrayOf(0x02))

        val result = dagEngine.ingest(payload)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, dag.stored(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_honestRoomCreatedGenesisFromUnknownAuthor_staysPending() = runTest {
        val crypto = DefaultCryptoProvider()
        val unknownEngine = dag.engine(FakeUnknownAuthorSignatureProvider())
        val genesis = RoomIds.createGenesis(
            crypto = crypto,
            genesisMessageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            createdAt = clock.now(),
            event = RoomEventPayload.RoomCreated(
                initialMemberIds = listOf(remoteAccount),
                roomName = "test-room",
                roomType = RoomType.TEXT_CHANNEL,
                spaceId = null,
            ),
        )

        val result = unknownEngine.ingest(genesis)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.PENDING, ingested.verificationState)
        assertEquals(VerificationState.PENDING, dag.stored(genesis.messageId)!!.verificationState)
    }

    @Test
    fun ingest_genesisWithMismatchedRoomId_storesAsRejected() = runTest {
        val crypto = DefaultCryptoProvider()
        val genesis = RoomIds.createGenesis(
            crypto = crypto,
            genesisMessageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            createdAt = clock.now(),
            event = RoomEventPayload.RoomCreated(
                initialMemberIds = listOf(remoteAccount),
                roomName = "test-room",
                roomType = RoomType.TEXT_CHANNEL,
                spaceId = null,
            ),
        ).copy(roomId = RoomId(Uuid.random()))

        val result = dagEngine.ingest(genesis)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, dag.stored(genesis.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomCreatedWithNonEmptyPrevIds_storesAsRejected() = runTest {
        val crypto = DefaultCryptoProvider()
        val genesis = RoomIds.createGenesis(
            crypto = crypto,
            genesisMessageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            createdAt = clock.now(),
            event = RoomEventPayload.RoomCreated(
                initialMemberIds = listOf(remoteAccount),
                roomName = "test-room",
                roomType = RoomType.TEXT_CHANNEL,
                spaceId = null,
            ),
        ).copy(prevIds = listOf(MessageId(Uuid.random())))

        val result = dagEngine.ingest(genesis)

        val ingested = result as IngestResult.BecameOrphan
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, dag.stored(genesis.messageId)!!.verificationState)
    }

    @Test
    fun ingest_unknownRoom_seedsRoomRow() = runTest {
        val freshRoom = RoomId(Uuid.random())
        val orphan = dag.text(freshRoom, listOf(MessageId(Uuid.random())), "pre-genesis")

        assertTrue(dagEngine.ingest(orphan) is IngestResult.BecameOrphan)
        assertNotNull(dag.rooms.roomOf(freshRoom))
    }

    @Test
    fun ingest_globalRoom_doesNotSeedRoomRow() = runTest {
        val payload = dag.text(RoomId.GLOBAL, listOf(MessageId(Uuid.random())), "global")

        val before = dag.rooms.roomOf(RoomId.GLOBAL)

        dagEngine.ingest(payload)

        assertEquals(before, dag.rooms.roomOf(RoomId.GLOBAL))
    }

    @Test
    fun appendJoin_unheldParents_storesOrphanWithHoldsAndProvisionalRoom() = runTest {
        val unheld = RoomId(Uuid.random())
        val parents = listOf(MessageId(Uuid.random()), MessageId(Uuid.random()))

        val join = dagEngine.appendJoin(unheld, parents)

        assertEquals(parents, join.prevIds)
        assertEquals(testAccount, join.senderAccountId)
        assertIs<RoomEventPayload.MemberJoin>(join.decodeEvent())
        val stored = dag.stored(join.messageId)!!
        assertTrue(stored.isOrphaned)
        assertFalse(stored.ancestryComplete)
        assertEquals(VerificationState.VERIFIED, stored.verificationState)
        assertEquals(RoomType.UNKNOWN, dag.rooms.roomOf(unheld)?.type)
        assertEquals(
            parents.toSet(),
            dag.causalHolds.findAll().filter { it.orphanedMessageId == join.messageId }.map { it.missingPrevId }.toSet(),
        )
    }

    @Test
    fun appendJoin_heldParents_isAnOrdinaryChainedNode() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))

        val join = dagEngine.appendJoin(roomId, listOf(first.messageId))

        val stored = dag.stored(join.messageId)!!
        assertFalse(stored.isOrphaned)
        assertTrue(stored.ancestryComplete)
        assertTrue(dag.causalHolds.findAll().isEmpty())
    }

    @Test
    fun appendJoin_noParents_isRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { dagEngine.appendJoin(roomId, emptyList()) }
        assertEquals(0, dag.storedCount())
    }

    @Test
    fun appendJoin_globalRoom_isRefused() = runTest {
        assertFailsWith<IllegalArgumentException> {
            dagEngine.appendJoin(RoomId.GLOBAL, listOf(MessageId(Uuid.random())))
        }
        assertEquals(0, dag.storedCount())
    }

    @Test
    fun createRoom_writesOwnerSettingsAndBansIntoTheGenesis() = runTest {
        val settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN))
        val genesis = dagEngine.createRoom(
            RoomCreatedDraft(
                memberAccountIds = setOf(testAccount, remoteAccount),
                roomName = "r",
                roomType = RoomType.TEXT_CHANNEL,
                spaceId = SpaceId(RoomId(Uuid.random())),
                owner = remoteAccount,
                settings = settings,
                bans = listOf(AccountId("banned")),
            ),
        )

        val event = genesis.decodeEvent() as RoomEventPayload.RoomCreated
        assertEquals(remoteAccount, event.owner)
        assertEquals(settings, event.settings)
        assertEquals(listOf(AccountId("banned")), event.bans)
    }

    @Test
    fun createRoom_spaceControl_derivesTheIdLikeAnyRoom() = runTest {
        val genesis = dagEngine.createRoom(RoomCreatedDraft(setOf(testAccount), "space", RoomType.SPACE_CONTROL))

        assertEquals(RoomIds.derive(DefaultCryptoProvider(), genesis), genesis.roomId)
        assertEquals(RoomType.SPACE_CONTROL, (genesis.decodeEvent() as RoomEventPayload.RoomCreated).roomType)
        assertEquals(RoomType.SPACE_CONTROL, dag.rooms.roomOf(genesis.roomId)?.type)
    }

    @Test
    fun append_unconfirmedDevice_isRefusedAndStoresNothing() = runTest {
        confirmation.provisional = true

        assertFailsWith<DagException.LocalDeviceUnconfirmed> { dagEngine.append(roomId, MessageDraft.Text("early")) }
        assertEquals(0, dag.storedCount())
    }

    @Test
    fun createRoom_unconfirmedDevice_isRefusedAndStoresNothing() = runTest {
        confirmation.provisional = true

        assertFailsWith<DagException.LocalDeviceUnconfirmed> {
            dagEngine.createRoom(RoomCreatedDraft(setOf(testAccount, remoteAccount), "r", RoomType.TEXT_CHANNEL))
        }
        assertEquals(0, dag.storedCount())
    }

    @Test
    fun appendJoin_unconfirmedDevice_isRefusedAndStoresNothing() = runTest {
        confirmation.provisional = true

        assertFailsWith<DagException.LocalDeviceUnconfirmed> {
            dagEngine.appendJoin(roomId, listOf(MessageId(Uuid.random())))
        }
        assertEquals(0, dag.storedCount())
    }

    @Test
    fun append_unconfirmedDeviceInGlobal_isLeftToTheGlobalProjector() = runTest {
        confirmation.provisional = true

        val draft = MessageDraft.GlobalEvent(GlobalEventPayload.RemoveDevice(remoteDeviceId))
        val payload = dagEngine.append(RoomId.GLOBAL, draft)

        assertNotNull(dag.stored(payload.messageId))
    }
}

/** Accepts every signature and records the bytes each verification was asked to check. */
private class RecordingSignatureProvider : SignatureProvider {
    val signedBytes = mutableListOf<ByteArray>()

    override suspend fun sign(message: ByteArray): ByteArray = byteArrayOf(0x01, 0x02, 0x03)

    override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean = true

    override suspend fun verifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean {
        this.signedBytes += signedBytes
        return true
    }
}
