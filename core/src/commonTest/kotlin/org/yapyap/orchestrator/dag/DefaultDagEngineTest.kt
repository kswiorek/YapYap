package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeCausalHoldRepository
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRejectingSignatureProvider
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.FakeUnknownAuthorSignatureProvider
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.BeforeTest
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

/**
 * Pure-Kotlin contract tests for [DefaultDagEngine] backed by fake in-memory repositories.
 * Safe to move to commonTest.
 */
class DefaultDagEngineTest {

    private lateinit var dagEngine: DefaultDagEngine
    private lateinit var messageRepo: FakeMessageRepository
    private lateinit var causalHoldRepo: FakeCausalHoldRepository
    private lateinit var roomRepo: FakeRoomRepository
    private lateinit var identityResolver: FakeIdentityResolver
    private lateinit var signatureProvider: FakeSignatureProvider
    private lateinit var clock: FakeClock

    private val testAccount = AccountId("dag-sender-account")
    private val remoteAccount = AccountId("dag-remote-account")
    private val testDeviceId = PeerId("test-device-id")
    private val remoteDeviceId = PeerId("remote-device-id")
    private val roomId = RoomId(Uuid.random())

    @BeforeTest
    fun setup() {
        messageRepo = FakeMessageRepository()
        causalHoldRepo = FakeCausalHoldRepository(messageRepo)
        roomRepo = FakeRoomRepository()
        identityResolver = FakeIdentityResolver(testAccount, testDeviceId)
        signatureProvider = FakeSignatureProvider()
        clock = FakeClock(epochSeconds(1_000_000L))
        dagEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomRepo,
            localIdentity = identityResolver,
            signatureProvider = signatureProvider,
            cryptoProvider = DefaultCryptoProvider(),
            clock = clock,
        )
    }

    @Test
    fun append_emptyRoom_assignsEmptyPrevIds() = runTest {
        val payload = dagEngine.append(roomId, MessageDraft.Text("first"))

        assertEquals(emptyList(), payload.prevIds)
        assertEquals(roomId, payload.roomId)
        assertEquals(testAccount, payload.senderAccountId)
        assertEquals("first", (payload as DagPayload.Text).text)
        assertEquals(clock.now(), payload.createdAt)
        assertFalse(messageRepo.findById(payload.messageId)!!.isOrphaned)
    }

    @Test
    fun append_chainsOffRoomFrontier() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        clock.advanceBy(1L.seconds)
        val second = dagEngine.append(roomId, MessageDraft.Text("second"))

        assertEquals(listOf(first.messageId), second.prevIds)
    }

    @Test
    fun append_concurrentMessagesFromSameSender_chainLinearly() = runTest {
        val a = dagEngine.append(roomId, MessageDraft.Text("a"))
        val b = dagEngine.append(roomId, MessageDraft.Text("b"))
        val c = dagEngine.append(roomId, MessageDraft.Text("c"))

        assertEquals(listOf(a.messageId), b.prevIds)
        assertEquals(listOf(b.messageId), c.prevIds)
    }

    @Test
    fun append_parkedFrontier_throwsFrontierUnavailable_andWritesNothing() = runTest {
        val orphan = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = clock.now(),
            text = "waiting for prev",
        )
        assertTrue(dagEngine.ingest(orphan) is IngestResult.BecameOrphan)
        assertEquals(1, messageRepo.byId.size)

        val failure = assertFailsWith<DagException.FrontierUnavailable> {
            dagEngine.append(roomId, MessageDraft.Text("blocked"))
        }
        assertEquals(roomId, failure.roomId)
        assertEquals(1, messageRepo.byId.size)
    }

    @Test
    fun append_rejectedOnlyRoom_throwsFrontierUnavailable() = runTest {
        messageRepo.insert(
            payload = DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = remoteAccount,
                authorDeviceId = remoteDeviceId,
                authorSignature = byteArrayOf(0x01, 0x02, 0x03),
                prevIds = emptyList(),
                createdAt = clock.now(),
                text = "forged",
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.REJECTED,
        )

        assertFailsWith<DagException.FrontierUnavailable> {
            dagEngine.append(roomId, MessageDraft.Text("blocked"))
        }
        assertEquals(1, messageRepo.byId.size)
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
        val orphan = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = genesisRoom,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(genesisId),
            createdAt = clock.now(),
            text = "waiting for prev",
        )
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

        val remotePayload = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(first.messageId),
            createdAt = clock.now(),
            text = "from remote",
        )

        val result = dagEngine.ingest(remotePayload)

        assertTrue(result is IngestResult.Inserted)
        assertEquals(remotePayload, result.payload)
        assertTrue(result.closedGapMissingPrevIds.isEmpty())
        assertFalse(messageRepo.findById(remotePayload.messageId)!!.isOrphaned)
    }

    @Test
    fun ingest_duplicateMessage_isDeduped_noNewRow() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        assertEquals(1, messageRepo.byId.size)

        // Ingesting an appended message is a dedup case.
        val result = dagEngine.ingest(first)
        assertNull(result)
        // No new row inserted.
        assertEquals(1, messageRepo.byId.size)
    }

    @Test
    fun ingest_missingPrev_returnsBecameOrphan_andCreatesGap() = runTest {
        val prevUuid = MessageId(Uuid.random())
        val msgUuid = MessageId(Uuid.random())
        val remotePayload = DagPayload.Text(
            messageId = msgUuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(prevUuid),
            createdAt = clock.now(),
            text = "i am orphaned",
        )

        val result = dagEngine.ingest(remotePayload)

        assertTrue(result is IngestResult.BecameOrphan)
        assertEquals(listOf(prevUuid), result.missingPrevIds)
        assertEquals(emptyList(), result.closedGapMissingPrevIds)
        assertTrue(messageRepo.findById(remotePayload.messageId)!!.isOrphaned)

        val gaps = causalHoldRepo.findByRoom(roomId)
        assertEquals(1, gaps.size)
        assertEquals(prevUuid, gaps[0].missingPrevId)
        assertEquals(msgUuid, gaps[0].orphanedMessageId)
    }

    @Test
    fun ingest_closesGapWhenMissingMessageArrives() = runTest {
        val prevUuid = MessageId(Uuid.random())
        val msgUuid = MessageId(Uuid.random())
        // 1. Ingest an orphan that references a missing prev.
        val orphan = DagPayload.Text(
            messageId = msgUuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(prevUuid),
            createdAt = clock.now(),
            text = "waiting for prev",
        )
        assertTrue(dagEngine.ingest(orphan) is IngestResult.BecameOrphan)
        assertEquals(1, causalHoldRepo.findByRoom(roomId).size)
        assertTrue(messageRepo.findById(orphan.messageId)!!.isOrphaned)

        // 2. Ingest the previously-missing message (prevId = null â†’ not orphaned).
        val missing = DagPayload.Text(
            messageId = prevUuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = emptyList(),
            createdAt = clock.now(),
            text = "i am the prev",
        )
        val missingResult = dagEngine.ingest(missing)

        // 3. The arrived message is Inserted; it closed the gap pointing at it.
        assertTrue(missingResult is IngestResult.Inserted)
        assertEquals(1, missingResult.closedGapMissingPrevIds.size)
        assertEquals(prevUuid, missingResult.closedGapMissingPrevIds[0])

        // Gap closed; orphan no longer flagged.
        assertEquals(0, causalHoldRepo.findByRoom(roomId).size)
        assertFalse(messageRepo.findById(orphan.messageId)!!.isOrphaned)
    }

    @Test
    fun ingest_closesMultipleGapsWaitingOnSameMessage() = runTest {
        val prevUuid = MessageId(Uuid.random())
        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())
        // Two orphans, both waiting for "missing-prev-id".
        val orphan1 = DagPayload.Text(
            messageId = msg1Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(prevUuid),
            createdAt = epochSeconds(10L),
            text = "a",
        )
        val orphan2 = DagPayload.Text(
            messageId = msg2Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(prevUuid),
            createdAt = epochSeconds(11L),
            text = "b",
        )
        dagEngine.ingest(orphan1)
        dagEngine.ingest(orphan2)
        assertEquals(2, causalHoldRepo.findByRoom(roomId).size)

        val missing = DagPayload.Text(
            messageId = prevUuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = emptyList(),
            createdAt = epochSeconds(9L),
            text = "the prev",
        )
        val result = dagEngine.ingest(missing)

        assertTrue(result is IngestResult.Inserted)
        assertEquals(2, result.closedGapMissingPrevIds.size)
        assertTrue(result.closedGapMissingPrevIds.all { it == prevUuid })

        assertEquals(0, causalHoldRepo.findByRoom(roomId).size)
        assertFalse(messageRepo.findById(orphan1.messageId)!!.isOrphaned)
        assertFalse(messageRepo.findById(orphan2.messageId)!!.isOrphaned)
    }

    @Test
    fun getMessagesInRoom_paginated_withCursor() = runTest {
        val m1 = dagEngine.append(roomId, MessageDraft.Text("a"))
        clock.advanceBy(1L.seconds)
        val m2 = dagEngine.append(roomId, MessageDraft.Text("b"))
        clock.advanceBy(1L.seconds)
        val m3 = dagEngine.append(roomId, MessageDraft.Text("c"))

        // First page of 2 (newest first).
        val page1 = messageRepo.findMessagesInRoomPageDesc(roomId, limit = 2, cursor = null)
            .map { it.payload }
        assertEquals(2, page1.size)
        assertEquals(m3.messageId, page1[0].messageId)
        assertEquals(m2.messageId, page1[1].messageId)

        // Cursor = oldest row in page1.
        val cursor = MessageCursor(
            createdAt = page1[1].createdAt,
            messageId = page1[1].messageId,
        )
        val page2 = messageRepo.findMessagesInRoomPageDesc(roomId, limit = 2, cursor = cursor)
            .map { it.payload }
        assertEquals(1, page2.size)
        assertEquals(m1.messageId, page2[0].messageId)
    }

    @Test
    fun getMessagesInRoom_emptyPagination_returnsEmpty() = runTest {
        val result = messageRepo.findMessagesInRoomPageDesc(roomId, limit = 10, cursor = null)
        assertTrue(result.isEmpty())
    }

    @Test
    fun openGaps_byRoom_filtersToRoom() = runTest {
        val prev1Uuid = MessageId(Uuid.random())
        val prev2Uuid = MessageId(Uuid.random())
        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())
        // Orphan in roomId.
        val orphan1 = DagPayload.Text(
            messageId = msg1Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(prev1Uuid),
            createdAt = epochSeconds(0L),
            text = "x",
        )
        dagEngine.ingest(orphan1)

        // Orphan in a second room.
        val otherRoom = RoomId(Uuid.random())
        val orphan2 = DagPayload.Text(
            messageId = msg2Uuid,
            roomId = otherRoom,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(prev2Uuid),
            createdAt = epochSeconds(0L),
            text = "y",
        )
        dagEngine.ingest(orphan2)

        val gapsInRoom = causalHoldRepo.findByRoom(roomId)
        assertEquals(1, gapsInRoom.size)
        assertEquals(msg1Uuid, gapsInRoom[0].orphanedMessageId)

        val gapsInOther = causalHoldRepo.findByRoom(otherRoom)
        assertEquals(1, gapsInOther.size)
        assertEquals(msg2Uuid, gapsInOther[0].orphanedMessageId)

        val allGaps = causalHoldRepo.findAll()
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
        val remotePayload = DagPayload.Text(
            messageId = msgUuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = clock.now(),
            text = "should be rejected",
        )

        // Replace with a rejecting signature provider
        val rejectingEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomRepo,
            localIdentity = identityResolver,
            signatureProvider = FakeRejectingSignatureProvider(),
            cryptoProvider = DefaultCryptoProvider(),
            clock = clock,
        )

        val result = rejectingEngine.ingest(remotePayload)

        // A message that fails authorship verification is still stored (so the DAG structure is
        // preserved and sync loops are avoided) but is marked REJECTED.
        val ingested = result as IngestResult.BecameOrphan
        assertEquals(VerificationState.REJECTED, ingested.verificationState)

        val stored = messageRepo.findById(msgUuid)
        assertNotNull(stored)
        assertEquals(VerificationState.REJECTED, stored.verificationState)
    }

    @Test
    fun ingest_receivedNode_verifiesOverReceivedBytesNotReEncoding() = runTest {
        val original = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = clock.now(),
            text = "hi",
            replyTo = MessageId(Uuid.random()),
            threadRoot = MessageId(Uuid.random()),
            threadName = "~~~",
        )
        // Invalid UTF-8 in the thread name: the current codec would write it back differently.
        val received = original.encode()
        val nameAt = (0..received.size - 3).first { received[it] == '~'.code.toByte() && received[it + 1] == received[it] }
        repeat(3) { received[nameAt + it] = 0xFF.toByte() }
        val recording = RecordingSignatureProvider()
        val recordingEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomRepo,
            localIdentity = identityResolver,
            signatureProvider = recording,
            cryptoProvider = DefaultCryptoProvider(),
            clock = clock,
        )
        val decoded = DagPayload.decode(received)

        recordingEngine.ingest(decoded)

        val signatureField = ByteWriter(16).also { it.writeNullableByteArray(decoded.authorSignature) }.toByteArray().size
        assertContentEquals(received.copyOfRange(0, received.size - signatureField), recording.signedBytes.single())
        assertFalse(recording.signedBytes.single().contentEquals((decoded as DagPayload.Text).copy().encodeForAuthorSigning()))
        assertContentEquals(received, messageRepo.findById(decoded.messageId)!!.payload.encode())
    }

    @Test
    fun ingest_opaqueNode_isStoredVerifiedAndChainableLikeText() = runTest {
        val first = dagEngine.append(roomId, MessageDraft.Text("first"))
        val newerWriter = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(first.messageId),
            createdAt = clock.now(),
            text = "unused",
        )
        val received = newerWriter.encodeNode(bodyVersion = 2, body = byteArrayOf(9, 8, 7))
        val recording = RecordingSignatureProvider()
        val recordingEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomRepo,
            localIdentity = identityResolver,
            signatureProvider = recording,
            cryptoProvider = DefaultCryptoProvider(),
            clock = clock,
        )
        val decoded = DagPayload.decode(received)
        assertIs<DagPayload.Opaque>(decoded)

        val result = recordingEngine.ingest(decoded)

        assertTrue(result is IngestResult.Inserted)
        assertEquals(VerificationState.VERIFIED, result.verificationState)
        val stored = messageRepo.findById(decoded.messageId)!!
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

        assertEquals(testDeviceId, payload.authorDeviceId)
        assertContentEquals(byteArrayOf(0x01, 0x02, 0x03), payload.authorSignature)
    }

    private fun textPayload(text: String = "pending") = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = remoteAccount,
        authorDeviceId = remoteDeviceId,
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        prevIds = listOf(MessageId(Uuid.random())),
        createdAt = clock.now(),
        text = text,
    )

    @Test
    fun reverifyPendingFor_knownAuthor_transitionsPendingToVerified() = runTest {
        val payload = textPayload()
        messageRepo.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.PENDING
        )

        val results = dagEngine.reverifyPendingFor(remoteDeviceId)

        val resolved = results.single()
        assertEquals(payload.messageId, resolved.messageId)
        assertEquals(VerificationState.PENDING, resolved.fromState)
        assertEquals(VerificationState.VERIFIED, resolved.toState)
        assertEquals(VerificationState.VERIFIED, messageRepo.findById(payload.messageId)!!.verificationState)
    }

    @Test
    fun reverifyPendingFor_unknownAuthor_keepsPending_emitsNothing() = runTest {
        val unknownEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomRepo,
            localIdentity = identityResolver,
            signatureProvider = FakeUnknownAuthorSignatureProvider(),
            cryptoProvider = DefaultCryptoProvider(),
            clock = clock,
        )
        val payload = textPayload()
        messageRepo.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.PENDING
        )

        val results = unknownEngine.reverifyPendingFor(remoteDeviceId)

        assertTrue(results.isEmpty())
        assertEquals(VerificationState.PENDING, messageRepo.findById(payload.messageId)!!.verificationState)
    }

    @Test
    fun reverifyPendingFor_roomEvent_transitionsPendingToVerified() = runTest {
        // Regression (docs/room events.md §9): the reverify hooks cover
        // RoomEvent uniformly with Text — unchanged behavior, and the room
        // projector writes no verdicts (no reverify ping-pong).
        val payload = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = clock.now(),
            eventBytes = RoomEventPayload.MemberAdd(remoteAccount).encode(),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        messageRepo.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.PENDING
        )

        val results = dagEngine.reverifyPendingFor(remoteDeviceId)

        val resolved = results.single()
        assertEquals(payload.messageId, resolved.messageId)
        assertEquals(VerificationState.PENDING, resolved.fromState)
        assertEquals(VerificationState.VERIFIED, resolved.toState)
        assertEquals(VerificationState.VERIFIED, messageRepo.findById(payload.messageId)!!.verificationState)
    }

    @Test
    fun reverifyAllPending_noPending_returnsEmpty() = runTest {
        assertTrue(dagEngine.reverifyAllPending().isEmpty())
    }

    @Test
    fun ingest_textWithEmptyPrevIdsInChatRoom_storesAsRejected() = runTest {
        val payload = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = emptyList(),
            createdAt = clock.now(),
            text = "forged genesis",
        )

        val result = dagEngine.ingest(payload)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, messageRepo.findById(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventNonGenesisWithEmptyPrevIds_storesAsRejected() = runTest {
        val payload = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            prevIds = emptyList(),
            createdAt = clock.now(),
            eventBytes = RoomEventPayload.MemberAdd(remoteAccount).encode(),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )

        val result = dagEngine.ingest(payload)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, messageRepo.findById(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_roomEventUndecodableBytes_storesAsRejected() = runTest {
        val payload = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            prevIds = emptyList(),
            createdAt = clock.now(),
            eventBytes = byteArrayOf(0x09),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )

        val result = dagEngine.ingest(payload)

        val ingested = result as IngestResult.Inserted
        assertEquals(VerificationState.REJECTED, ingested.verificationState)
        assertEquals(VerificationState.REJECTED, messageRepo.findById(payload.messageId)!!.verificationState)
    }

    @Test
    fun ingest_honestRoomCreatedGenesisFromUnknownAuthor_staysPending() = runTest {
        val crypto = DefaultCryptoProvider()
        val unknownEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomRepo,
            localIdentity = identityResolver,
            signatureProvider = FakeUnknownAuthorSignatureProvider(),
            cryptoProvider = crypto,
            clock = clock,
        )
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
        assertEquals(VerificationState.PENDING, messageRepo.findById(genesis.messageId)!!.verificationState)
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
        assertEquals(VerificationState.REJECTED, messageRepo.findById(genesis.messageId)!!.verificationState)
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
        assertEquals(VerificationState.REJECTED, messageRepo.findById(genesis.messageId)!!.verificationState)
    }

    @Test
    fun ingest_unknownRoom_seedsRoomRow() = runTest {
        val freshRoom = RoomId(Uuid.random())
        val orphan = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = freshRoom,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = clock.now(),
            text = "pre-genesis",
        )

        assertTrue(dagEngine.ingest(orphan) is IngestResult.BecameOrphan)
        assertTrue(freshRoom in roomRepo.roomsOfPeer(testDeviceId))
    }

    @Test
    fun ingest_globalRoom_doesNotSeedRoomRow() = runTest {
        val payload = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId.GLOBAL,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDeviceId,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = clock.now(),
            text = "global",
        )

        dagEngine.ingest(payload)

        assertTrue(RoomId.GLOBAL !in roomRepo.roomsOfPeer(testDeviceId))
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
