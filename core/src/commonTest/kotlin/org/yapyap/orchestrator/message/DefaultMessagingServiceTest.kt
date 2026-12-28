package org.yapyap.orchestrator.message

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.e2ee.testMessageLimits
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.pipeline.DefaultInboundMessagePipeline
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.message.DefaultMessagingService
import org.yapyap.orchestrator.runtime.message.FanoutReport
import org.yapyap.orchestrator.runtime.message.MessageEvent
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.ReactionSummary
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.Gap
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MAX_FILE_NAME_CHARS
import org.yapyap.protocol.MAX_MIME_TYPE_CHARS
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceDirectory
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.DeviceRouteStore
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.TypingIndicatorEvent
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.InMemoryMessageDeliveryRepository
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.NoopMessageCarrier
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.readTracker
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Pure-Kotlin contract tests for [org.yapyap.orchestrator.runtime.message.DefaultMessagingService] backed by fake in-memory repos.
 * Safe to move to commonTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultMessagingServiceTest {

    private lateinit var dagEngine: DefaultDagEngine
    private lateinit var messageRepo: FakeMessageRepository
    private lateinit var causalHoldRepo: FakeCausalHoldRepository
    private lateinit var identityResolver: FakeIdentityResolver
    private lateinit var clock: FakeClock
    private lateinit var router: RecordingRouter
    private lateinit var roomMembershipRepo: FakeRoomRepository
    private lateinit var roomEvents: RecordingRoomEventProjector

    private val localAccount = AccountId("msg-local-account")
    private val remoteAccount = AccountId("msg-remote-account")
    private val roomId = RoomId(Uuid.random())

    @BeforeTest
    fun setup() {
        messageRepo = FakeMessageRepository()
        causalHoldRepo = FakeCausalHoldRepository(messageRepo)
        identityResolver = FakeIdentityResolver(localAccount)
        clock = FakeClock(epochSeconds(1_000_000L))
        router = RecordingRouter()
        roomEvents = RecordingRoomEventProjector()
        roomMembershipRepo = FakeRoomRepository(mapOf(roomId to listOf(localAccount, remoteAccount)))
        messageRepo.roomRepository = roomMembershipRepo
        dagEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomMembershipRepo,
            directRooms = NoDirectRooms,
            identityReader = FakeLocalConfirmation(),
            localIdentity = identityResolver,
            clock = clock,
            signatureProvider = FakeSignatureProvider(),
            cryptoProvider = DefaultCryptoProvider(),
        )
    }

    private fun startStack(
        scope: TestScope,
        pipeline: DefaultInboundMessagePipeline,
        service: DefaultMessagingService,
    ) {
        // Long-running collectors (pipeline + service subscribers) go on backgroundScope so
        // runTest cancels them automatically when the test body completes — otherwise they stay
        // active forever and runTest reports UncompletedCoroutinesError.
        pipeline.start(scope.backgroundScope)
        service.start(scope.backgroundScope)
        scope.advanceUntilIdle()
    }

    private fun newService(
        pipeline: DefaultInboundMessagePipeline = DefaultInboundMessagePipeline(router.messages, dagEngine),
        maxTextMessageBytes: Int = testMessageLimits().maxTextMessageBytes,
        maxContentBytes: Int = testMessageLimits().maxContentBytes,
        outgoingAttachments: OutgoingAttachments = FakeOutgoingAttachments(),
        localCallNodes: Flow<DagPayload.Call> = emptyFlow(),
    ): DefaultMessagingService {
        return DefaultMessagingService(
            dagEngine = dagEngine,
            messageCarrier = router.messages,
            pipeline = pipeline,
            roomRepository = roomMembershipRepo,
            messageRepository = messageRepo,
            deliveryRepository = InMemoryMessageDeliveryRepository(messageRepo),
            causalHoldRepository = causalHoldRepo,
            localIdentity = identityResolver,
            maxTextMessageBytes = maxTextMessageBytes,
            maxContentBytes = maxContentBytes,
            orchestratorConfig = MutableStateFlow(OrchestratorConfig()),
            outgoingAttachments = outgoingAttachments,
            localCallNodes = localCallNodes,
            roomEvents = roomEvents,
            readTracker = readTracker(messageRepo, roomMembershipRepo, identityResolver, pipeline = pipeline, dagEngine = dagEngine),
        )
    }

    @Test
    fun sendTextMessage_wakesOtherMembersButNotOurOwnDevices() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        service.sendMessage(roomId, Message("wake up"))

        assertEquals(listOf(remoteAccount), router.wakeTargets)
    }

    @Test
    fun sendTextMessage_appendsToDag_andFansOutToAllMembers() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("hello from local"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        // Report counts other members only — the self fan-out (multi-device push) is excluded.
        assertEquals(FanoutReport(membersTotal = 1, membersQueued = 1, membersPullOnly = 0), sent.fanout)
        // Fan-out still reaches all room members — no account-level self-filter (router handles device skip).
        assertEquals(2, router.sentTargets.size)
        assertTrue(router.sentTargets.contains(remoteAccount))
        assertTrue(router.sentTargets.contains(localAccount))

        // DAG contains the message.
        val messages = messageRepo.findAllInRoom(roomId).map { it.payload }
        assertEquals(1, messages.size)
        assertEquals("hello from local", (messages[0] as DagPayload.Text).text)
        assertEquals(localAccount, messages[0].senderAccountId)
        // Text-only sends stay synchronous and get no report: the result is the report.
        assertTrue(service.outgoingSends.value.isEmpty())
    }

    @Test
    fun sendMessage_withPickedFiles_importsPublishesAndPushesSmallFiles() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                content = "look at this",
                pickedFiles = listOf(
                    PickedFile(
                        "photo.jpg",
                        "image/jpeg",
                        FileSource.LocalPath(Path("/tmp/photo.jpg")),
                        keepCopy = true
                    ),
                ),
            ),
        )

        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        // The report survives the landing: it is removed only when the GUI acknowledges it.
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        // The message carries the imported attachment.
        val stored = messageRepo.findAllInRoom(roomId).map { it.payload }.single()
        val attachments = (stored as DagPayload.Text).attachments
        assertEquals(1, attachments.size)
        assertEquals("photo.jpg", attachments.single().fileName)
        assertEquals(1024L, attachments.single().totalBytes)
        assertEquals(OutgoingSendState.Sent(stored.messageId), report.state)
        assertEquals(listOf("photo.jpg"), report.files.map { it.fileName })
        assertNull(report.files.single().refusal)
        // The display item carries the attachment as the message states it.
        val attachment = attachments.single()
        assertEquals(
            listOf(
                MessageAttachment(
                    attachment.fileId,
                    attachment.fileName,
                    attachment.mimeType,
                    attachment.totalBytes
                )
            ),
            assertIs<MessageDisplayItem.Text>(service.getMessage(stored.messageId)).attachments,
        )
        // Small files push to every member (local + remote).
        assertEquals(
            setOf(localAccount, remoteAccount),
            outgoingAttachments.pushed.map { it.second }.toSet(),
        )
    }

    @Test
    fun sendMessage_withLargePickedFile_publishesAndHandsThePushToRouting() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, _ ->
                files.map { PrepareResult.Prepared(preparedAttachment(it, 100L * 1024 * 1024)) }
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                content = "big one",
                pickedFiles = listOf(
                    PickedFile(
                        "big.bin",
                        "application/octet-stream",
                        FileSource.LocalPath(Path("/tmp/big.bin")),
                        keepCopy = false
                    ),
                ),
            ),
        )

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        // Sending no longer skips large files: every attachment goes to the carrier, which
        // silently no-ops a push above the network's small-file limit (large files are pull-only).
        assertEquals(
            setOf(localAccount, remoteAccount),
            outgoingAttachments.pushed.map { it.second }.toSet(),
        )
    }

    @Test
    fun sendMessage_withFiles_startsPushesAfterTheTextFanOut() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val order = mutableListOf<String>()
        val outgoingAttachments = FakeOutgoingAttachments(
            onStartPushes = { order += "push" },
        )
        router.onSendMessage = { order += "text" }
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                content = "text first",
                pickedFiles = listOf(
                    PickedFile("a.bin", null, FileSource.LocalPath(Path("/tmp/a.bin")), keepCopy = true),
                ),
            ),
        )

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        val firstPush = order.indexOf("push")
        assertTrue(firstPush > 0, "the pushes start after the text fan-out: $order")
        assertEquals(
            listOf("text", "text"),
            order.subList(0, firstPush),
            "every member got the text before any push started: $order",
        )
        assertEquals(1, order.count { it == "push" }, "startPushes runs once for the message: $order")
    }

    @Test
    fun startAndStop_neverTouchOutgoingAttachments() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)

        startStack(this, pipeline, service)
        service.stop()
        advanceUntilIdle()

        assertTrue(
            outgoingAttachments.calls.isEmpty(),
            "the service owns neither the startup pass nor a tmp cleanup job: ${outgoingAttachments.calls}",
        )
    }

    @Test
    fun sendMessage_overTheFrameBudget_refusesBeforeAnyImport() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val picked = PickedFile("f.bin", null, FileSource.LocalPath(Path("/tmp/f.bin")), keepCopy = true)
        val text = "ten bytes!"
        val attachmentBytes =
            MessageAttachment.encodedSizeFor(picked.fileName, picked.mimeType, hasPixelSize = false)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(
            pipeline,
            maxContentBytes = text.encodeToByteArray().size + attachmentBytes - 1,
            outgoingAttachments = outgoingAttachments,
        )
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message(text, pickedFiles = listOf(picked)))

        val refused = assertIs<SendMessageResult.Refused>(result)
        assertEquals(SendRefusal.TooLarge, refused.reason)
        assertEquals(0, outgoingAttachments.prepareCalls, "the frame is checked before any import")
        assertEquals(0, messageRepo.findAllInRoom(roomId).size)
        assertTrue(service.outgoingSends.value.isEmpty(), "nothing was accepted, so there is no report")
    }

    @Test
    fun sendMessage_exactlyAtTheFrameBudget_isAccepted() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val picked = PickedFile("f.bin", null, FileSource.LocalPath(Path("/tmp/f.bin")), keepCopy = true)
        val text = "ten bytes!"
        val attachmentBytes =
            MessageAttachment.encodedSizeFor(picked.fileName, picked.mimeType, hasPixelSize = false)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(
            pipeline,
            maxContentBytes = text.encodeToByteArray().size + attachmentBytes,
            outgoingAttachments = outgoingAttachments,
        )
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message(text, pickedFiles = listOf(picked)))

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertEquals(1, outgoingAttachments.prepareCalls)
        assertEquals(1, messageRepo.findAllInRoom(roomId).size, "a message that fits the frame lands")
    }

    @Test
    fun sendMessage_manyFiles_withinTheFrameBudget_isAccepted() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        // No attachment count: the removed 16-entry limit no longer bounds a send.
        val many = List(20) { PickedFile("f$it.bin", null, FileSource.LocalPath(Path("/tmp/f$it.bin")), true) }
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("many", pickedFiles = many))

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        val stored = messageRepo.findAllInRoom(roomId).map { it.payload }.single() as DagPayload.Text
        assertEquals(20, stored.attachments.size)
    }

    /**
     * The pre-import estimate uses the picked metadata, but the wire carries the stored
     * descriptor's name and MIME type. When those encode larger and push the message over the
     * budget, the append path must re-check and refuse before anything is written.
     */
    @Test
    fun sendMessage_storedMetadataEncodesLarger_thanTheEstimate_refusesTooLargeAndReleases() =
        runTest(UnconfinedTestDispatcher()) {
            val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
            val picked = PickedFile("s.bin", null, FileSource.LocalPath(Path("/tmp/s.bin")), keepCopy = true)
            // Valid attachment metadata (within the shared caps) that is much longer than the pick.
            val storedName = "n".repeat(MAX_FILE_NAME_CHARS - ".bin".length) + ".bin"
            val storedMime = "a".repeat(MAX_MIME_TYPE_CHARS)
            val stored = MessageAttachment(
                FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                storedName,
                storedMime,
                1024L,
            )
            val text = "ok"
            val budget = text.encodeToByteArray().size +
                    MessageAttachment.encodedSizeFor(picked.fileName, picked.mimeType, hasPixelSize = false)
            // The premise: the estimate fits exactly, the stored metadata does not.
            assertTrue(
                text.encodeToByteArray().size + stored.encodedSize() > budget,
                "the stored attachment must overflow the budget the estimate fits",
            )
            val outgoingAttachments = FakeOutgoingAttachments(
                prepareResult = { _, _ -> listOf(PrepareResult.Prepared(stored)) },
            )
            val service = newService(
                pipeline,
                maxContentBytes = budget,
                outgoingAttachments = outgoingAttachments,
            )
            startStack(this, pipeline, service)

            val result = service.sendMessage(roomId, Message(text, pickedFiles = listOf(picked)))

            val preparing = assertIs<SendMessageResult.Preparing>(result)
            advanceUntilIdle()

            assertEquals(0, messageRepo.findAllInRoom(roomId).size, "the over-budget message is never appended")
            assertTrue(router.sentTargets.isEmpty(), "nothing is fanned out")
            val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
            assertEquals(OutgoingSendState.Failed(SendRefusal.TooLarge), report.state)
            assertEquals(listOf(stored), outgoingAttachments.released.flatten(), "the prepared copies are released")
            assertTrue(outgoingAttachments.confirmed.isEmpty(), "nothing is confirmed")
        }

    @Test
    fun sendMessage_prepareThrows_reportsSendFailed_andAppendsNothing() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { _, _ -> throw IllegalStateException("the store is gone") },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                "explode",
                pickedFiles = listOf(
                    PickedFile("a.bin", null, FileSource.LocalPath(Path("/tmp/a.bin")), keepCopy = true),
                    PickedFile("b.bin", null, FileSource.LocalPath(Path("/tmp/b.bin")), keepCopy = true),
                ),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()

        assertEquals(0, messageRepo.findAllInRoom(roomId).size, "an unexpected prepare failure appends nothing")
        assertTrue(router.sentTargets.isEmpty())
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId], "the report survives the failure")
        assertEquals(OutgoingSendState.Failed(SendRefusal.SendFailed), report.state)
        assertTrue(outgoingAttachments.released.isEmpty(), "prepare threw before it handed any attachment back")
    }

    @Test
    fun sendMessage_failedAppend_reportsTheRefusal_andReleasesTheCopy() = runTest(UnconfinedTestDispatcher()) {
        dagEngine.ingest(
            DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = remoteAccount,
                prevIds = listOf(MessageId(Uuid.random())),
                createdAt = clock.now(),
                text = "waiting for prev",
                authorDeviceId = PeerId("test-device"),
                authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            ),
        )
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                "with file",
                pickedFiles = listOf(
                    PickedFile(
                        "a.bin",
                        null,
                        FileSource.LocalPath(Path("/tmp/a.bin")),
                        keepCopy = true
                    )
                )
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertEquals(1, outgoingAttachments.released.size, "failed append releases the imported copy")
        assertTrue(outgoingAttachments.confirmed.isEmpty(), "nothing landed, so nothing is confirmed")
        assertEquals(1, messageRepo.byId.size, "nothing appended")
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Failed(SendRefusal.HistoryIncomplete), report.state)
    }

    @Test
    fun sendMessage_unreadableFile_isRefusalNotException() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, _ -> files.map { PrepareResult.Refused(SendRefusal.FileUnreadable) } },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)
        val before = messageRepo.byId.size

        val result = service.sendMessage(
            roomId,
            Message(
                "bad",
                pickedFiles = listOf(
                    PickedFile(
                        "missing.bin",
                        null,
                        FileSource.LocalPath(Path("/nope.bin")),
                        keepCopy = true
                    )
                )
            ),
        )
        // Async: Preparing at once, then the background prepare refuses.
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertEquals(before, messageRepo.byId.size, "unreadable file never appends")
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Failed(null), report.state, "every file refused, no send-level reason")
        assertEquals(SendRefusal.FileUnreadable, report.files.single().refusal)
    }

    @Test
    fun sendMessage_partlyRefused_appendsThePreparedFile_andReportsBoth() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, _ ->
                listOf(
                    PrepareResult.Prepared(preparedAttachment(files[0])),
                    PrepareResult.Refused(SendRefusal.NoSpace),
                )
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                "partial",
                pickedFiles = listOf(
                    PickedFile("ok.bin", null, FileSource.LocalPath(Path("/tmp/ok.bin")), keepCopy = true),
                    PickedFile("bad.bin", null, FileSource.LocalPath(Path("/tmp/bad.bin")), keepCopy = true),
                ),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()

        // Partial success: the message lands with the prepared file only.
        val stored = messageRepo.findAllInRoom(roomId).map { it.payload }.single() as DagPayload.Text
        assertEquals("partial", stored.text)
        assertEquals(listOf("ok.bin"), stored.attachments.map { it.fileName })
        // The report lists every picked file, the refused one with its reason.
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Sent(stored.messageId), report.state)
        assertEquals(listOf("ok.bin", "bad.bin"), report.files.map { it.fileName })
        assertNull(report.files[0].refusal)
        assertEquals(SendRefusal.NoSpace, report.files[1].refusal)
        // Only the prepared file is pushed and confirmed; a refusal is not a release.
        assertEquals(listOf("ok.bin"), outgoingAttachments.confirmed.single().map { it.fileName })
        assertTrue(outgoingAttachments.released.isEmpty())
    }

    @Test
    fun sendMessage_everyFileRefused_appendsNothingEvenWithText() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, _ -> files.map { PrepareResult.Refused(SendRefusal.NoSpace) } },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                "text about the files",
                pickedFiles = listOf(
                    PickedFile("a.bin", null, FileSource.LocalPath(Path("/tmp/a.bin")), keepCopy = true),
                    PickedFile("b.bin", null, FileSource.LocalPath(Path("/tmp/b.bin")), keepCopy = true),
                ),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()

        assertEquals(0, messageRepo.findAllInRoom(roomId).size, "no file landed, so not even the text is sent")
        assertTrue(router.sentTargets.isEmpty())
        // The text stays in the report for the composer.
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Failed(null), report.state)
        assertEquals("text about the files", report.content)
        assertEquals(listOf("a.bin", "b.bin"), report.files.map { it.fileName })
        assertTrue(report.files.all { it.refusal == SendRefusal.NoSpace })
        // The failed report also persists until the GUI acknowledges it.
        service.acknowledgeSend(preparing.sendId)
        assertNull(service.outgoingSends.value[preparing.sendId])
    }

    @Test
    fun sendMessage_twoConcurrentSends_keepSeparateReportsAndFiles() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val firstGate = CompletableDeferred<Unit>()
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, _ ->
                // The first send parks mid-hash while the second runs to completion.
                if (files.single().fileName == "first.bin") firstGate.await()
                files.map { PrepareResult.Prepared(preparedAttachment(it)) }
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val first = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "first send",
                    listOf(PickedFile("first.bin", null, FileSource.LocalPath(Path("/tmp/first.bin")), true))
                ),
            ),
        )
        val second = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "second send",
                    listOf(PickedFile("second.bin", null, FileSource.LocalPath(Path("/tmp/second.bin")), true))
                ),
            ),
        )

        assertEquals(2, service.outgoingSends.value.size, "each send owns its report")
        assertEquals(listOf("first.bin"), service.outgoingSends.value.getValue(first.sendId).files.map { it.fileName })
        assertEquals(
            listOf("second.bin"),
            service.outgoingSends.value.getValue(second.sendId).files.map { it.fileName },
            "the second send never overwrites the first send's report",
        )
        assertEquals(OutgoingSendState.Preparing, service.outgoingSends.value.getValue(first.sendId).state)
        assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(second.sendId).state)

        firstGate.complete(Unit)
        advanceUntilIdle()

        val firstSent = assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(first.sendId).state)
        val secondSent = assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(second.sendId).state)
        assertTrue(firstSent.messageId != secondSent.messageId, "each send landed its own message")
        assertEquals(2, messageRepo.findAllInRoom(roomId).size)
    }

    @Test
    fun sendMessage_perFileProgress_updatesOnlyThatFile() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val progressGate = CompletableDeferred<Unit>()
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, onProgress ->
                onProgress(0, 512, 1024)
                onProgress(1, 128, 4096)
                progressGate.await()
                files.mapIndexed { index, file ->
                    PrepareResult.Prepared(preparedAttachment(file, if (index == 0) 1024 else 4096))
                }
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val preparing = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "progress",
                    listOf(
                        PickedFile("a.bin", null, FileSource.LocalPath(Path("/tmp/a.bin")), true),
                        PickedFile("b.bin", null, FileSource.LocalPath(Path("/tmp/b.bin")), true),
                    ),
                ),
            ),
        )

        val midHash = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Preparing, midHash.state)
        assertEquals(512L, midHash.files[0].hashedBytes, "file 0 reports its own bytes")
        assertEquals(1024L, midHash.files[0].totalBytes)
        assertEquals(128L, midHash.files[1].hashedBytes, "file 1 starts from its own count, not the send's")
        assertEquals(4096L, midHash.files[1].totalBytes)
        assertTrue(
            midHash.files[0].hashedBytes <= midHash.files[0].totalBytes &&
                    midHash.files[1].hashedBytes <= midHash.files[1].totalBytes,
            "per-file progress never exceeds a file's own total",
        )

        progressGate.complete(Unit)
        advanceUntilIdle()
        val landed = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(1024L, landed.files[0].hashedBytes)
        assertEquals(4096L, landed.files[1].hashedBytes)
    }

    @Test
    fun sendMessage_returnsBeforeHashEnds_messageAppearsOnceHashFinishes() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        var releaseHash: (() -> Unit)? = null
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files, _ ->
                // Simulate slow hashing: wait until the test releases it.
                kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    releaseHash = {
                        cont.resume(files.map { PrepareResult.Prepared(preparedAttachment(it)) }) { _, _, _ -> }
                    }
                }
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)
        val before = messageRepo.byId.size

        val result = service.sendMessage(
            roomId,
            Message(
                "slow",
                pickedFiles = listOf(
                    PickedFile(
                        "s.bin",
                        null,
                        FileSource.LocalPath(Path("/tmp/s.bin")),
                        keepCopy = true
                    )
                )
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        // Returns before hashing ends: no message yet, the report says Preparing.
        assertEquals(before, messageRepo.byId.size)
        val pending = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertEquals(OutgoingSendState.Preparing, pending.state)

        releaseHash?.invoke()
        advanceUntilIdle()
        assertEquals(before + 1, messageRepo.byId.size, "message appears once hashing finishes")
        val landed = assertNotNull(service.outgoingSends.value[preparing.sendId])
        assertIs<OutgoingSendState.Sent>(landed.state)
    }

    @Test
    fun acknowledgeSend_whilePreparing_cancelsTheHash_andRemovesTheReport() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        var cancelled = false
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { _, _ ->
                try {
                    kotlinx.coroutines.delay(10_000.milliseconds)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw e
                }
                error("the hash must not finish after the report is acknowledged")
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)
        val before = messageRepo.byId.size

        val result = service.sendMessage(
            roomId,
            Message(
                "cancel",
                pickedFiles = listOf(
                    PickedFile(
                        "c.bin",
                        null,
                        FileSource.LocalPath(Path("/tmp/c.bin")),
                        keepCopy = true
                    )
                )
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        // Only acknowledgement removes a report: it is still there until then.
        assertEquals(
            OutgoingSendState.Preparing,
            assertNotNull(service.outgoingSends.value[preparing.sendId]).state,
        )
        service.acknowledgeSend(preparing.sendId)
        advanceUntilIdle()

        assertEquals(before, messageRepo.byId.size, "cancelled send never lands")
        assertTrue(cancelled, "acknowledging a preparing report cancels its job")
        assertNull(service.outgoingSends.value[preparing.sendId], "the report is removed")
        assertTrue(outgoingAttachments.released.isEmpty(), "nothing to release: prepare never finished")
    }

    @Test
    fun acknowledgeSend_removesAFinishedReport_andKeepsTheMessage() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val result = service.sendMessage(
            roomId,
            Message(
                "done",
                pickedFiles = listOf(PickedFile("d.bin", null, FileSource.LocalPath(Path("/tmp/d.bin")), true)),
            ),
        )
        val preparing = assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        val report = assertNotNull(service.outgoingSends.value[preparing.sendId])
        val messageId = assertIs<OutgoingSendState.Sent>(report.state).messageId

        service.acknowledgeSend(preparing.sendId)

        assertNull(service.outgoingSends.value[preparing.sendId], "acknowledge removes the finished report")
        assertNotNull(service.getMessage(messageId), "the message itself stays")
        // Idempotent: acknowledging again is a no-op.
        service.acknowledgeSend(preparing.sendId)
        assertNull(service.outgoingSends.value[preparing.sendId])
    }

    @Test
    fun stop_clearsEveryReport_andCancelsAStillPreparingSend() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments()
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        // One finished report.
        val finished = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message(
                    "done",
                    listOf(PickedFile("done.bin", null, FileSource.LocalPath(Path("/tmp/done.bin")), true))
                ),
            ),
        )
        advanceUntilIdle()
        assertIs<OutgoingSendState.Sent>(service.outgoingSends.value.getValue(finished.sendId).state)

        // One still preparing.
        var cancelled = false
        outgoingAttachments.prepareResult = { _, _ ->
            try {
                kotlinx.coroutines.delay(10_000.milliseconds)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw e
            }
            error("the preparing send must not finish after stop")
        }
        val pending = assertIs<SendMessageResult.Preparing>(
            service.sendMessage(
                roomId,
                Message("pending", listOf(PickedFile("p.bin", null, FileSource.LocalPath(Path("/tmp/p.bin")), true))),
            ),
        )
        assertEquals(2, service.outgoingSends.value.size, "both reports are present before the stop")
        assertEquals(OutgoingSendState.Preparing, service.outgoingSends.value.getValue(pending.sendId).state)

        service.stop()
        advanceUntilIdle()

        assertTrue(service.outgoingSends.value.isEmpty(), "stop clears every report")
        assertTrue(cancelled, "the still-preparing send's job is cancelled")
        assertEquals(1, messageRepo.findAllInRoom(roomId).size, "only the finished send's message exists")
    }

    @Test
    fun sendTextMessage_parkedFrontier_returnsHistoryIncomplete_andSendsNothing() =
        runTest(UnconfinedTestDispatcher()) {
            dagEngine.ingest(
                DagPayload.Text(
                    messageId = MessageId(Uuid.random()),
                    roomId = roomId,
                    senderAccountId = remoteAccount,
                    prevIds = listOf(MessageId(Uuid.random())),
                    createdAt = clock.now(),
                    text = "waiting for prev",
                    authorDeviceId = PeerId("test-device"),
                    authorSignature = byteArrayOf(0x01, 0x02, 0x03),
                ),
            )
            val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
            val service = newService(pipeline)
            startStack(this, pipeline, service)

            val result = service.sendMessage(roomId, Message("hello from local"))

            val refused = assertIs<SendMessageResult.Refused>(result)
            assertEquals(SendRefusal.HistoryIncomplete, refused.reason)
            assertTrue(router.sentTargets.isEmpty())
            assertEquals(1, messageRepo.byId.size)
        }

    @Test
    fun sendTextMessage_toRoomOfOnlyTheLocalAccount_returnsSuccessWithZeroPeers() =
        runTest(UnconfinedTestDispatcher()) {
            roomMembershipRepo.commitFold(
                roomId, "", RoomType.TEXT_CHANNEL, null, RoomSettings.STANDALONE,
                listOf(
                    RoomMember(
                        localAccount,
                        RoomMemberRole.MEMBER,
                        RoomMemberStatus.ACTIVE,
                        accessBits = setOf(AccessBit.READ, AccessBit.WRITE)
                    )
                ),
                emptyMap(),
            )
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("no peers here"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        assertEquals(FanoutReport(membersTotal = 0, membersQueued = 0, membersPullOnly = 0), sent.fanout)
            assertEquals(listOf(localAccount), router.sentTargets.toList())
    }

    @Test
    fun sendTextMessage_oversizedText_returnsTooLarge_andDoesNotAppendToDag() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(
            pipeline,
            maxTextMessageBytes = 8,
        )
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("this text is too long"))

        val refused = assertIs<SendMessageResult.Refused>(result)
        assertEquals(SendRefusal.TooLarge, refused.reason)
        assertEquals(0, router.sentTargets.size)
        assertEquals(0, messageRepo.findAllInRoom(roomId).size)
    }

    @Test
    fun openRoom_loadsInitialPage() = runTest(UnconfinedTestDispatcher()) {
        // Pre-seed two messages in the DAG (distinct timestamps for a deterministic order).
        dagEngine.append(roomId, MessageDraft.Text("msg-1"))
        clock.advanceBy(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("msg-2"))

        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(2, items.size)
        // Oldest -> newest rendering.
        assertTrue(items[0] is MessageDisplayItem.Text)
        assertEquals("msg-1", (items[0] as MessageDisplayItem.Text).text)
        assertTrue(items[1] is MessageDisplayItem.Text)
        assertEquals("msg-2", (items[1] as MessageDisplayItem.Text).text)
        window.close()
    }

    @Test
    fun sendTextMessage_updatesOpenWindow() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()
        assertTrue(window.displayItems.value.isEmpty())

        service.sendMessage(roomId, Message("window update"))
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        val item = items[0]
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("window update", item.text)
        assertEquals(localAccount, item.accountId)
        window.close()
    }

    @Test
    fun incomingMessage_updatesOpenWindow_withSenderTimestamp() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val msg1Uuid = MessageId(Uuid.random())

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        // Structural genesis rule: only RoomCreated may have empty prevIds.
        // Seed a local base so the remote message has a resolvable parent.
        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        val remoteTimestamp = epochSeconds(1_000_500L)
        val incoming = DagPayload.Text(
            messageId = msg1Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(base.messageId),
            createdAt = remoteTimestamp,
            text = "hello from remote",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(incoming)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        val item = items[0]
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals(remoteAccount, item.accountId)
        // Sender's composition timestamp is preserved, not the receiver's time.
        assertEquals(remoteTimestamp, item.timestamp)
    }

    @Test
    fun incomingOutOfOrderMessage_showsGapIndicator() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val msg1Uuid = MessageId(Uuid.random())
        val prevUuid = MessageId(Uuid.random())

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val orphan = DagPayload.Text(
            messageId = msg1Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(prevUuid),
            createdAt = clock.now(),
            text = "i am orphaned",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(orphan)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(2, items.size)
        // The gap stands for the missing predecessor, so it comes before the orphan.
        assertTrue(items[0] is MessageDisplayItem.Gap)
        assertTrue(items[1] is MessageDisplayItem.Text)
        assertEquals(listOf(prevUuid), (items[0] as MessageDisplayItem.Gap).missingPrevIds)
    }

    @Test
    fun gapClosure_removesGapFromWindow() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val msg1Uuid = MessageId(Uuid.random())
        val prevUuid = MessageId(Uuid.random())

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        // Structural genesis rule: the missing parent itself needs a parent.
        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        // Orphan arrives.
        val orphan = DagPayload.Text(
            messageId = msg1Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(prevUuid),
            createdAt = epochSeconds(1_000_500L),
            text = "waiting",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(orphan)
        advanceUntilIdle()

        assertEquals(2, window.displayItems.value.size)
        assertTrue(window.displayItems.value.any { it is MessageDisplayItem.Gap })

        // The previously-missing message arrives.
        val missing = DagPayload.Text(
            messageId = prevUuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(base.messageId),
            createdAt = epochSeconds(1_000_400L),
            text = "i am the prev",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(missing)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(2, items.size)
        assertEquals(0, items.count { it is MessageDisplayItem.Gap })
        // Both are text items now.
        assertTrue(items.all { it is MessageDisplayItem.Text })
        // Older first: missing (createdAt=1_000_400) then orphan (1_000_500).
        assertEquals("i am the prev", (items[0] as MessageDisplayItem.Text).text)
        assertEquals("waiting", (items[1] as MessageDisplayItem.Text).text)
    }

    @Test
    fun newMessage_ofAnyAccount_emitsEvent() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())

        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        // Structural genesis rule: only RoomCreated may have empty prevIds.
        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        // From remote → emits a content-free signal (no preview: the GUI re-pulls
        // roomPreview, so hidden messages never leak through notification).
        val remoteIncoming = DagPayload.Text(
            messageId = msg1Uuid,
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(base.messageId),
            createdAt = clock.now(),
            text = "hi from remote",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(remoteIncoming)
        advanceUntilIdle()

        assertEquals(1, received.size)
        assertEquals(roomId, received[0].roomId)
        assertEquals(remoteAccount, received[0].senderAccountId)
        val item = received[0].item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("hi from remote", item.text)
        assertEquals(msg1Uuid, item.messageId)

        // From another device of ours: an event too, the room's preview changes with it.
        received.clear()
        val selfIncoming = DagPayload.Text(
            messageId = msg2Uuid,
            roomId = roomId,
            senderAccountId = localAccount,
            prevIds = listOf(msg1Uuid),
            createdAt = clock.now(),
            text = "from me",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(selfIncoming)
        advanceUntilIdle()
        assertEquals(listOf(msg2Uuid), received.map { it.item.messageId })

        collectorJob.cancel()
    }

    @Test
    fun sendMessage_text_emitsEventWithThePreviewReady() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        dagEngine.append(roomId, MessageDraft.Text("base"))
        clock.advanceBy(1L.seconds)
        val previews = mutableListOf<MessageDisplayItem?>()
        val collectorJob = backgroundScope.launch {
            service.messageEvents.collect { previews += service.roomPreview(it.roomId)?.item }
        }

        assertIs<SendMessageResult.Sent>(service.sendMessage(roomId, Message("mine")))

        assertEquals("mine", assertIs<MessageDisplayItem.Text>(previews.single()).text)
        collectorJob.cancel()
    }

    @Test
    fun incomingMessage_hiddenAuthor_emitsNoEvent() = runTest(UnconfinedTestDispatcher()) {
        // Negative test (d3): a stranger-injection message is stored but the
        // author has no member row, so the emit-side policy filter must
        // suppress the notification — the event carries content, so the
        // filter (not contentlessness) is the enforcement.
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        val stranger = AccountId("msg-stranger")
        router.emitIncoming(
            DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = stranger,
                prevIds = listOf(base.messageId),
                createdAt = clock.now(),
                text = "stranger smuggles",
                authorDeviceId = PeerId("test-device"),
                authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            )
        )
        advanceUntilIdle()

        // Stored (it went through the whole path) but never notified.
        assertTrue(messageRepo.byId.values.any { it.payload.senderAccountId == stranger })
        assertTrue(messageRepo.byId.values.none { it.verificationState == VerificationState.REJECTED })
        assertTrue(received.isEmpty())

        collectorJob.cancel()
    }

    @Test
    fun globalEvent_doesNotUpdateWindow_andDoesNotEmitEvent() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 100)
        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        val globalEvent = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = remoteAccount,
            prevIds = emptyList(),
            createdAt = clock.now(),
            eventBytes = byteArrayOf(0x01),
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(globalEvent)
        advanceUntilIdle()

        // Window stays empty (GlobalEvent filtered out).
        assertEquals(0, window.displayItems.value.size)
        // No event: control-plane payloads have no display item, so the
        // collector's displayability gate stops them before the emit path.
        assertEquals(0, received.size)

        collectorJob.cancel()
    }

    @Test
    fun roomEvent_doesNotUpdateWindow_andDoesNotEmitEvent() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 100)
        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        val base = dagEngine.append(roomId, MessageDraft.Text("base"))
        val roomEvent = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = listOf(base.messageId),
            createdAt = clock.now(),
            eventBytes = RoomEventPayload.MemberAdd(remoteAccount).encode(),
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(roomEvent)
        advanceUntilIdle()

        // Window stays empty (RoomEvent filtered out, never mapped to a display item).
        assertEquals(0, window.displayItems.value.size)
        assertEquals(0, received.size)

        collectorJob.cancel()
    }

    @Test
    fun loadOlder_paginatesBackward() = runTest(UnconfinedTestDispatcher()) {
        // Three messages: m1 (oldest), m2, m3 (newest).
        dagEngine.append(roomId, MessageDraft.Text("a"))
        clock.advanceBy(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("b"))
        clock.advanceBy(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("c"))

        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 2)
        advanceUntilIdle()

        // Page size 2: shows m2 and m3 (newest), oldest->newest render.
        assertEquals(2, window.displayItems.value.size)
        assertEquals("b", (window.displayItems.value[0] as MessageDisplayItem.Text).text)
        assertEquals("c", (window.displayItems.value[1] as MessageDisplayItem.Text).text)
        assertTrue(window.hasMoreOlder.value)

        val loaded = window.loadOlder(pageSize = 10)
        advanceUntilIdle()

        assertEquals(1, loaded)
        // Now we have all three: m1 (newly prepended), m2, m3.
        assertEquals(3, window.displayItems.value.size)
        assertEquals("a", (window.displayItems.value[0] as MessageDisplayItem.Text).text)
        assertFalse(window.hasMoreOlder.value)
    }

    // ------------------------------------------------------------------
    // Anchored windows: opening around a message, loadNewer, jumpTo
    // ------------------------------------------------------------------

    private suspend fun seedRun(count: Int, threadRoot: MessageId? = null): List<DagPayload.Text> =
        (1..count).map { seedText(remoteAccount, "m$it", tick = it.toLong(), threadRoot = threadRoot) }

    private fun RoomMessageWindow.texts(): List<String> =
        displayItems.value.map { (it as MessageDisplayItem.Text).text }

    @Test
    fun openRoom_withAnchor_loadsHalfAPageEachSideOfIt() = runTest(UnconfinedTestDispatcher()) {
        val run = seedRun(10)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)

        val window = service.openRoom(roomId, initialPageSize = 4, anchor = run[4].messageId)
        advanceUntilIdle()

        assertEquals(listOf("m3", "m4", "m5", "m6", "m7"), window.texts())
        assertTrue(window.hasMoreOlder.value)
        assertTrue(window.hasMoreNewer.value)
    }

    @Test
    fun openRoom_withAnchorNearThePresent_hasNothingNewerOnceTheSideRunsShort() = runTest(UnconfinedTestDispatcher()) {
        val run = seedRun(10)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)

        val window = service.openRoom(roomId, initialPageSize = 4, anchor = run[8].messageId)
        advanceUntilIdle()

        assertEquals(listOf("m7", "m8", "m9", "m10"), window.texts())
        assertFalse(window.hasMoreNewer.value)
        assertTrue(window.hasMoreOlder.value)
    }

    @Test
    fun openRoom_withUnknownAnchor_opensAtTheLatestMessages() = runTest(UnconfinedTestDispatcher()) {
        seedRun(6)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)

        val window = service.openRoom(roomId, initialPageSize = 4, anchor = MessageId(Uuid.random()))
        advanceUntilIdle()

        assertEquals(listOf("m3", "m4", "m5", "m6"), window.texts())
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun openRoom_withAThreadMessageAsAnchor_opensAtTheLatestMessages() = runTest(UnconfinedTestDispatcher()) {
        val root = seedText(remoteAccount, "root", tick = 1L)
        val reply = seedText(remoteAccount, "reply", tick = 2L, threadRoot = root.messageId)
        seedText(remoteAccount, "after", tick = 3L)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)

        val window = service.openRoom(roomId, initialPageSize = 2, anchor = reply.messageId)
        advanceUntilIdle()

        assertEquals(listOf("root", "after"), window.texts())
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun jumpTo_anAnchor_reloadsAroundIt_andNullGoesBackToTheLatest() = runTest(UnconfinedTestDispatcher()) {
        val run = seedRun(10)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)
        val window = service.openRoom(roomId, initialPageSize = 4)
        advanceUntilIdle()

        assertTrue(window.jumpTo(run[1].messageId, pageSize = 4))
        assertEquals(listOf("m1", "m2", "m3", "m4"), window.texts())
        assertFalse(window.hasMoreOlder.value)
        assertTrue(window.hasMoreNewer.value)

        assertTrue(window.jumpTo(null, pageSize = 4))
        assertEquals(listOf("m7", "m8", "m9", "m10"), window.texts())
        assertTrue(window.hasMoreOlder.value)
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun jumpTo_anInvalidAnchor_returnsFalseAndLeavesTheWindow() = runTest(UnconfinedTestDispatcher()) {
        seedRun(6)
        val hidden = seedText(remoteAccount, "rejected", tick = 7L, state = VerificationState.REJECTED)
        val stranger = seedText(AccountId("msg-stranger"), "stranger", tick = 8L)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)
        val window = service.openRoom(roomId, initialPageSize = 4)
        advanceUntilIdle()
        val before = window.displayItems.value

        for (anchor in listOf(MessageId(Uuid.random()), hidden.messageId, stranger.messageId)) {
            assertFalse(window.jumpTo(anchor))
        }

        assertEquals(before, window.displayItems.value)
        assertFalse(window.hasMoreNewer.value)
    }

    @Test
    fun loadNewer_appendsPagesUntilTheWindowIsAtThePresent() = runTest(UnconfinedTestDispatcher()) {
        val run = seedRun(10)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)
        val window = service.openRoom(roomId, initialPageSize = 2, anchor = run[1].messageId)
        advanceUntilIdle()
        assertEquals(listOf("m1", "m2", "m3"), window.texts())

        assertEquals(4, window.loadNewer(pageSize = 4))
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5", "m6", "m7"), window.texts())
        assertTrue(window.hasMoreNewer.value)

        assertEquals(3, window.loadNewer(pageSize = 4))
        assertEquals(10, window.displayItems.value.size)
        assertFalse(window.hasMoreNewer.value)
        assertEquals(0, window.loadNewer(pageSize = 4))
    }

    @Test
    fun onNewItem_whileTheWindowHasMoreNewer_isNotInserted_andIsReadAtThePresent() = runTest(UnconfinedTestDispatcher()) {
        val run = seedRun(6)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val window = service.openRoom(roomId, initialPageSize = 2, anchor = run[1].messageId)
        advanceUntilIdle()
        assertEquals(listOf("m1", "m2", "m3"), window.texts())

        clock.advanceBy(1L.seconds)
        service.sendMessage(roomId, Message("live"))
        advanceUntilIdle()

        assertEquals(listOf("m1", "m2", "m3"), window.texts())
        assertEquals(3, window.loadNewer(pageSize = 3))
        assertEquals(1, window.loadNewer(pageSize = 4))
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5", "m6", "live"), window.texts())
        assertFalse(window.hasMoreNewer.value)

        clock.advanceBy(1L.seconds)
        service.sendMessage(roomId, Message("later"))
        advanceUntilIdle()

        assertEquals("later", window.texts().last())
    }

    @Test
    fun openThread_withAnchor_loadsAroundItWithinTheThread() = runTest(UnconfinedTestDispatcher()) {
        val root = seedText(remoteAccount, "root", tick = 1L)
        val inThread = seedRun(8, threadRoot = root.messageId)
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)

        val thread = service.openThread(roomId, root.messageId, initialPageSize = 4, anchor = inThread[3].messageId)
        advanceUntilIdle()

        assertEquals(listOf("m2", "m3", "m4", "m5", "m6"), thread.texts())
        assertTrue(thread.hasMoreOlder.value)
        assertTrue(thread.hasMoreNewer.value)
        assertFalse(thread.jumpTo(root.messageId))
        assertEquals(2, thread.loadNewer(pageSize = 10))
        assertEquals("m8", thread.texts().last())
    }

    // ------------------------------------------------------------------
    // roomPreview (docs/modules/room events.md §3: latest *visible* message)
    // ------------------------------------------------------------------

    private suspend fun seedText(
        sender: AccountId,
        text: String,
        tick: Long,
        state: VerificationState = VerificationState.VERIFIED,
        threadRoot: MessageId? = null,
        prevIds: List<MessageId> = emptyList(),
    ): DagPayload.Text {
        val msg = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = sender,
            prevIds = prevIds,
            createdAt = epochSeconds(tick),
            text = text,
            threadRoot = threadRoot,
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        messageRepo.insert(
            payload = msg,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = state,
        )
        return msg
    }

    @Test
    fun roomPreview_returnsNewestVisibleMessage() = runTest(UnconfinedTestDispatcher()) {
        seedText(localAccount, "old", tick = 1L)
        seedText(remoteAccount, "new", tick = 2L)
        val service = newService()

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        assertEquals(remoteAccount, preview.senderAccountId)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("new", item.text)
        assertEquals(epochSeconds(2L), preview.timestamp)
    }

    @Test
    fun openRoom_leavesThreadMessagesOut_andTheRootCarriesItsSummary() = runTest(UnconfinedTestDispatcher()) {
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))
        clock.advanceBy(1L.seconds)
        dagEngine.append(roomId, MessageDraft.Text("in thread", threadRoot = root.messageId, threadName = "Plans"))
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)

        val window = service.openRoom(roomId)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        val shown = items.single() as MessageDisplayItem.Text
        assertEquals("root", shown.text)
        assertEquals(1, shown.thread?.replyCount)
        assertEquals("Plans", shown.thread?.name)
        window.close()
    }

    @Test
    fun sendMessage_inAThread_landsInTheThreadWindow_andUpdatesTheRootSummary() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))
        val main = service.openRoom(roomId)
        val thread = service.openThread(roomId, root.messageId)
        advanceUntilIdle()

        clock.advanceBy(1L.seconds)
        service.sendMessage(roomId, Message("first reply", threadRoot = root.messageId))
        advanceUntilIdle()

        assertEquals(listOf("first reply"), thread.displayItems.value.map { (it as MessageDisplayItem.Text).text })
        val shownRoot = main.displayItems.value.single() as MessageDisplayItem.Text
        assertEquals(root.messageId, shownRoot.messageId)
        assertEquals(1, shownRoot.thread?.replyCount)
        assertEquals(listOf(root.messageId), service.threads(roomId).map { it.rootId })
        main.close()
        thread.close()
    }

    @Test
    fun sendMessage_threadRootInsideAThread_postsInTheTopThread() = runTest(UnconfinedTestDispatcher()) {
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))
        val inThread = dagEngine.append(roomId, MessageDraft.Text("reply", threadRoot = root.messageId))

        service.sendMessage(roomId, Message("nested?", threadRoot = inThread.messageId))
        advanceUntilIdle()

        val sent = messageRepo.findAllInRoom(roomId).map { it.payload }.filterIsInstance<DagPayload.Text>()
            .single { it.text == "nested?" }
        assertEquals(root.messageId, sent.threadRoot)
    }

    @Test
    fun sendMessage_replyTo_isCarriedToTheDisplayItem() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val quoted = dagEngine.append(roomId, MessageDraft.Text("quoted"))
        val window = service.openRoom(roomId)
        advanceUntilIdle()

        clock.advanceBy(1L.seconds)
        service.sendMessage(roomId, Message("answer", replyTo = quoted.messageId))
        advanceUntilIdle()

        val answer = window.displayItems.value.last() as MessageDisplayItem.Text
        assertEquals(quoted.messageId, answer.replyTo)
        window.close()
    }

    @Test
    fun sendMessage_threadNameTooLong_isRefusedTooLarge_andAppendsNothing() = runTest(UnconfinedTestDispatcher()) {
        val service = newService()
        startStack(this, DefaultInboundMessagePipeline(router.messages, dagEngine), service)
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))

        val result = service.sendMessage(
            roomId,
            Message("hi", threadRoot = root.messageId, threadName = "x".repeat(service.maxThreadNameChars + 1)),
        )

        assertEquals(SendMessageResult.Refused(SendRefusal.TooLarge), result)
        assertEquals(1, messageRepo.findAllInRoom(roomId).size)
    }

    @Test
    fun getMessage_neverMemberAuthor_returnsNull() = runTest(UnconfinedTestDispatcher()) {
        val visible = seedText(remoteAccount, "member", tick = 1L)
        val hidden = seedText(AccountId("msg-stranger"), "stranger", tick = 2L)
        val service = newService()

        assertNotNull(service.getMessage(visible.messageId))
        assertNull(service.getMessage(hidden.messageId))
    }

    @Test
    fun search_mapsHitsToDisplayItems_inRoom_andSkipsHiddenOnes() = runTest(UnconfinedTestDispatcher()) {
        val older = seedText(remoteAccount, "the needle in a haystack", tick = 1L)
        val newer = seedText(remoteAccount, "another needle", tick = 2L)
        seedText(remoteAccount, "hay only", tick = 3L)
        seedText(AccountId("msg-stranger"), "stranger needle", tick = 4L)
        seedText(remoteAccount, "rejected needle", tick = 5L, state = VerificationState.REJECTED)
        val service = newService()

        val page = service.search("needle", roomId)
        val hits = page.hits

        assertEquals(listOf(newer.messageId, older.messageId), hits.map { it.item.messageId })
        assertEquals(roomId, hits.first().roomId)
        assertEquals(
            MessageSearchHit(
                roomId,
                MessageDisplayItem.Text(
                    messageId = older.messageId,
                    accountId = remoteAccount,
                    timestamp = older.createdAt,
                    text = "the needle in a haystack",
                    attachments = emptyList(),
                ),
            ),
            hits.last(),
        )
        assertNull(page.next)
        assertEquals(SearchTerms.of("needle"), page.terms)
        assertEquals(hits, service.search("needle").hits)
        assertEquals(emptyList(), service.search("   ").hits)
        assertEquals(emptyList(), service.search("needle", RoomId(Uuid.random())).hits)
    }

    @Test
    fun search_fullPage_continuesStrictlyAfterItsCursorUntilTheLastPage() = runTest(UnconfinedTestDispatcher()) {
        val oldest = seedText(remoteAccount, "needle one", tick = 1L)
        val middle = seedText(remoteAccount, "needle two", tick = 2L)
        val newest = seedText(remoteAccount, "needle three", tick = 3L)
        val service = newService()

        val first = service.search("needle", roomId, limit = 2)
        val second = service.search("needle", roomId, after = first.next, limit = 2)

        assertEquals(listOf(newest.messageId, middle.messageId), first.hits.map { it.item.messageId })
        assertNotNull(first.next)
        assertEquals(listOf(oldest.messageId), second.hits.map { it.item.messageId })
        assertNull(second.next)
    }

    @Test
    fun search_limitOutsideTheAllowedRange_isRejected() = runTest(UnconfinedTestDispatcher()) {
        seedText(remoteAccount, "needle", tick = 1L)
        val service = newService()

        for (bad in listOf(-1, 0, 201)) {
            assertFailsWith<IllegalArgumentException>("limit $bad") { service.search("needle", roomId, limit = bad) }
        }
        assertEquals(1, service.search("needle", roomId, limit = 200).hits.size)
    }

    @Test
    fun roomPreview_skipsNeverMemberMessages() = runTest(UnconfinedTestDispatcher()) {
        // Negative test (d3): the newest message is VERIFIED stranger-injection
        // content — no room_members row — and must never surface as the preview.
        val stranger = AccountId("msg-stranger")
        seedText(remoteAccount, "member says hi", tick = 1L)
        seedText(stranger, "stranger smuggles", tick = 2L)
        val service = newService()

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        assertEquals(remoteAccount, preview.senderAccountId)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("member says hi", item.text)
    }

    @Test
    fun roomPreview_removedMemberInClosureMessage_renders() = runTest(UnconfinedTestDispatcher()) {
        // Member-era history renders: the message is an ancestor of the removal
        // node, so it is inside the removal boundary (no badge anymore — the
        // boundary is the whole rule).
        val era = seedLinkedText(remoteAccount, "before i left", tick = 1L, parents = emptyList())
        seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)
        val service = newService()

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("before i left", item.text)
    }

    @Test
    fun roomPreview_removedMemberPostRemovalOnly_returnsNull() = runTest(UnconfinedTestDispatcher()) {
        // Negative test (d3): the only text from the removed author provably
        // postdates the removal (descends from the removal node) — hidden, and
        // the removal event itself has no display item, so nothing renders.
        val removal = seedRemoval(remoteAccount, parents = emptyList(), tick = 2L)
        seedLinkedText(remoteAccount, "post removal spam", tick = 3L, parents = listOf(removal.messageId))
        val service = newService()

        assertNull(service.roomPreview(roomId))
    }

    @Test
    fun roomPreview_removedMemberBackdatedMessage_hidden() = runTest(UnconfinedTestDispatcher()) {
        // Negative test (d3): a backdated forgery chains onto pre-removal tips but
        // is concurrent with the removal — not its ancestor — so it hides and the
        // preview falls back to the member-era message.
        val era = seedLinkedText(remoteAccount, "era", tick = 1L, parents = emptyList())
        seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)
        seedLinkedText(remoteAccount, "backdated forgery", tick = 3L, parents = listOf(era.messageId))
        val service = newService()

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("era", item.text)
    }

    @Test
    fun removedMemberOrphan_hiddenInWindow_stillHiddenAfterChaining_visibleAfterReAdd() =
        runTest(UnconfinedTestDispatcher()) {
            val era = seedLinkedText(remoteAccount, "era", tick = 1L, parents = emptyList())
            seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)
            val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
            val service = newService(pipeline)
            startStack(this, pipeline, service)

            val window = service.openRoom(roomId, initialPageSize = 100)
            advanceUntilIdle()
            assertEquals(1, window.displayItems.value.size)

            // Orphan from the removed author with a fabricated missing parent:
            // hidden from the live window (no text, no gap indicator).
            val fabricated = MessageId(Uuid.random())
            val orphan = DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = roomId,
                senderAccountId = remoteAccount,
                prevIds = listOf(fabricated),
                createdAt = epochSeconds(3L),
                text = "orphaned spam",
                authorDeviceId = PeerId("test-device"),
                authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            )
            router.emitIncoming(orphan)
            advanceUntilIdle()

            assertEquals(1, window.displayItems.value.size)
            assertEquals("era", (window.displayItems.value[0] as MessageDisplayItem.Text).text)
            assertFalse(messageRepo.isRenderable(roomId, orphan.messageId))

            // The missing parent arrives and the orphan chains — still outside the
            // removal closure (the closure is frozen at the removal node), so still
            // hidden.
            val lateParent = DagPayload.Text(
                messageId = fabricated,
                roomId = roomId,
                senderAccountId = remoteAccount,
                prevIds = listOf(era.messageId),
                createdAt = epochSeconds(4L),
                text = "late parent",
                authorDeviceId = PeerId("test-device"),
                authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            )
            messageRepo.insert(lateParent, isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED)
            assertFalse(messageRepo.isRenderable(roomId, orphan.messageId))
            assertFalse(messageRepo.isRenderable(roomId, lateParent.messageId))

            // Re-add reveals everything again — nothing was lost.
            roomMembershipRepo.upsertMember(roomId, remoteAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
            assertTrue(messageRepo.isRenderable(roomId, orphan.messageId))
            window.close()
        }

    @Test
    fun removedMemberReAdded_messagesVisibleAgain() = runTest(UnconfinedTestDispatcher()) {
        val era = seedLinkedText(remoteAccount, "era", tick = 1L, parents = emptyList())
        val removal = seedRemoval(remoteAccount, parents = listOf(era.messageId), tick = 2L)
        seedLinkedText(remoteAccount, "post removal", tick = 3L, parents = listOf(removal.messageId))
        val service = newService()

        // While removed, the newest visible message is the member-era one.
        assertEquals("era", ((service.roomPreview(roomId)!!.item) as MessageDisplayItem.Text).text)

        roomMembershipRepo.upsertMember(roomId, remoteAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)

        assertEquals("post removal", ((service.roomPreview(roomId)!!.item) as MessageDisplayItem.Text).text)
    }

    /** Seeds a text message whose payload names [parents] as its prevIds (the insert records the edges). */
    private suspend fun seedLinkedText(
        sender: AccountId,
        text: String,
        tick: Long,
        parents: List<MessageId>,
    ): DagPayload.Text = seedText(sender, text, tick, prevIds = parents)

    /**
     * Stores a removal node (a RoomEvent has no display item, like production)
     * and flips the target's row to REMOVED with the node as the boundary.
     */
    private suspend fun seedRemoval(
        target: AccountId,
        parents: List<MessageId>,
        tick: Long,
    ): DagPayload.RoomEvent {
        val removal = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = localAccount,
            prevIds = parents,
            createdAt = epochSeconds(tick),
            eventBytes = RoomEventPayload.MemberRemove(target, null).encode(),
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        messageRepo.insert(
            removal,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        roomMembershipRepo.upsertMember(
            roomId,
            target,
            RoomMemberRole.MEMBER,
            RoomMemberStatus.REMOVED,
            removal.messageId
        )
        return removal
    }

    @Test
    fun roomPreview_skipsRejected_returnsPending() = runTest(UnconfinedTestDispatcher()) {
        // The page read is verdict-filtered exactly as before (PENDING renders
        // per the sprint-2 orphan UX; REJECTED never does).
        seedText(remoteAccount, "pending identity", tick = 1L, state = VerificationState.PENDING)
        seedText(remoteAccount, "proven forgery", tick = 2L, state = VerificationState.REJECTED)
        val service = newService()

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("pending identity", item.text)
    }

    @Test
    fun roomPreview_allHidden_returnsNull() = runTest(UnconfinedTestDispatcher()) {
        seedText(AccountId("msg-stranger"), "nobody vouches", tick = 1L)
        val service = newService()

        assertNull(service.roomPreview(roomId))
    }

    @Test
    fun roomPreview_passesFullTextToGui() = runTest(UnconfinedTestDispatcher()) {
        // Truncation is a GUI concern: the service hands over the full text.
        val long = "x".repeat(120)
        seedText(remoteAccount, long, tick = 1L)
        val service = newService()

        val preview = service.roomPreview(roomId)

        assertNotNull(preview)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals(long, item.text)
    }

    @Test
    fun roomPreview_deferredMember_convergesWhenRowLands() = runTest(UnconfinedTestDispatcher()) {
        // The author's account row has not landed yet: no room_members row, so
        // the (genuine, VERIFIED) message hides exactly like a never-member's.
        val latecomer = AccountId("msg-latecomer")
        seedText(latecomer, "i was here all along", tick = 1L)
        val service = newService()
        assertNull(service.roomPreview(roomId))

        // GLOBAL commit lands the identity; the re-fold commits the member row.
        roomMembershipRepo.upsertMember(roomId, latecomer, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)

        val preview = service.roomPreview(roomId)
        assertNotNull(preview)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("i was here all along", item.text)
    }

    @Test
    fun sendTextMessage_fanOut_skipsRemovedMembers() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.removeMember(roomId, remoteAccount)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("hello"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        // The self fan-out (multi-device push) is excluded from the report.
        assertEquals(FanoutReport(membersTotal = 0, membersQueued = 0, membersPullOnly = 0), sent.fanout)
        // REMOVED rows never receive fan-out: only the local account is targeted.
        assertEquals(listOf(localAccount), router.sentTargets)
    }

    @Test
    fun sendTextMessage_removedLocalAccount_refused() = runTest(UnconfinedTestDispatcher()) {
        // A removed local account cannot append to the room — refused before any
        // write, so the sender's own messages cannot silently vanish either.
        roomMembershipRepo.upsertMember(
            roomId,
            localAccount,
            RoomMemberRole.MEMBER,
            RoomMemberStatus.REMOVED,
            MessageId(Uuid.random())
        )
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("should not send"))

        val refused = assertIs<SendMessageResult.Refused>(result)
        assertEquals(SendRefusal.NotMember, refused.reason)
        assertTrue(router.sentTargets.isEmpty())
        assertTrue(messageRepo.byId.isEmpty())
    }

    @Test
    fun typingIndicator_fromRemovedOrStranger_ignored() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        // Sanity: an ACTIVE member's typing registers (then expires via idle-timeout).
        router.emitTyping(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        advanceTimeBy(7201.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())

        // A removed member's typing is ignored — never registers (its idle-timeout
        // would only fire 2h after receipt, so absence here means ignored, not expired).
        roomMembershipRepo.upsertMember(
            roomId,
            remoteAccount,
            RoomMemberRole.MEMBER,
            RoomMemberStatus.REMOVED,
            MessageId(Uuid.random())
        )
        router.emitTyping(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())

        // A never-member's typing is ignored too.
        router.emitTyping(TypingIndicatorEvent(AccountId("msg-stranger"), roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())
    }

    // --- access bits (docs/modules/spaces/spaces.md §C.2, I15) ---------------------------------------------------

    /** Commits [account]'s row of the test room with exactly [bits], as the fold would after a bit change. */
    private suspend fun commitBits(account: AccountId, bits: Set<AccessBit>) {
        val rows = roomMembershipRepo.memberStatusesOfRoom(roomId)
            .map { if (it.accountId == account) it.copy(accessBits = bits) else it }
        roomMembershipRepo.commitFold(
            roomId,
            "room",
            RoomType.TEXT_CHANNEL,
            null,
            RoomSettings.STANDALONE,
            rows,
            emptyMap()
        )
    }

    @Test
    fun sendMessage_localWithoutWrite_isRefusedNotPermitted() = runTest(UnconfinedTestDispatcher()) {
        commitBits(localAccount, setOf(AccessBit.READ, AccessBit.REACT))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("muted"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotPermitted), result)
        assertTrue(messageRepo.byId.isEmpty())
        assertTrue(router.sentTargets.isEmpty())
    }

    @Test
    fun sendMessage_localBanned_isRefusedNotMember() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.upsertMember(roomId, localAccount, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, null)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("banned"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotMember), result)
        assertTrue(messageRepo.byId.isEmpty())
    }

    @Test
    fun sendMessage_localInvitedOnly_isRefusedNotMember() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.upsertMember(roomId, localAccount, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED, null)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("not yet"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotMember), result)
        assertTrue(messageRepo.byId.isEmpty())
    }

    @Test
    fun sendMessage_noLocalRow_isRefusedNotMember() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.commitFold(
            roomId,
            "room",
            RoomType.TEXT_CHANNEL,
            null,
            RoomSettings.STANDALONE,
            emptyList(),
            emptyMap()
        )
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("stranger"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotMember), result)
        assertTrue(messageRepo.byId.isEmpty())
    }

    /** Commits the test room as a control room where [localRole] and a plain remote member hold what the fold gives: READ. */
    private suspend fun commitControlRoom(localRole: RoomMemberRole) = roomMembershipRepo.commitFold(
        roomId, "space", RoomType.SPACE_CONTROL, null, RoomSettings.STANDALONE,
        listOf(
            RoomMember(localAccount, localRole, RoomMemberStatus.ACTIVE, accessBits = setOf(AccessBit.READ)),
            RoomMember(
                remoteAccount,
                RoomMemberRole.MEMBER,
                RoomMemberStatus.ACTIVE,
                accessBits = setOf(AccessBit.READ)
            ),
        ),
        emptyMap(),
    )

    private val controlRoomRoles = listOf(RoomMemberRole.OWNER, RoomMemberRole.ADMIN, RoomMemberRole.MEMBER)

    @Test
    fun sendMessage_controlRoom_isRefusedNotPermittedForEveryRole() = runTest(UnconfinedTestDispatcher()) {
        for (role in controlRoomRoles) {
            commitControlRoom(role)
            val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
            val service = newService(pipeline)
            startStack(this, pipeline, service)

            val result = service.sendMessage(roomId, Message("no content here"))

            assertEquals(SendMessageResult.Refused(SendRefusal.NotPermitted), result, "role $role")
            assertTrue(messageRepo.byId.isEmpty())
        }
    }

    @Test
    fun reactAndPin_controlRoom_areRefusedNotPermittedForEveryRole() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val target = MessageId(Uuid.random())
        for (role in controlRoomRoles) {
            commitControlRoom(role)

            assertEquals(
                Outcome.Refused(SendRefusal.NotPermitted),
                service.react(roomId, target, "+1", add = true),
                "react as $role",
            )
            assertEquals(
                Outcome.Refused(SendRefusal.NotPermitted),
                service.pin(roomId, target, add = true),
                "pin as $role",
            )
        }
        assertTrue(roomEvents.pins.isEmpty())
    }

    @Test
    fun setTyping_controlRoom_announcesNothingForEveryRole() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        for (role in controlRoomRoles) {
            commitControlRoom(role)

            service.setTyping(roomId, true)
            advanceUntilIdle()

            assertTrue(router.typingRooms.isEmpty(), "role $role")
        }
    }

    @Test
    fun typingIndicator_inControlRoom_isDropped() = runTest(UnconfinedTestDispatcher()) {
        commitControlRoom(RoomMemberRole.OWNER)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        router.emitTyping(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)

        assertTrue(service.typingState.value[roomId].isNullOrEmpty())
    }

    @Test
    fun react_localWithoutReact_isRefusedNotPermitted() = runTest(UnconfinedTestDispatcher()) {
        commitBits(localAccount, setOf(AccessBit.READ, AccessBit.WRITE))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.react(roomId, MessageId(Uuid.random()), "+1", add = true)

        assertEquals(Outcome.Refused(SendRefusal.NotPermitted), result)
        assertTrue(messageRepo.byId.isEmpty())
        assertTrue(router.sentTargets.isEmpty())
    }

    @Test
    fun pin_memberHoldingPin_publishesThroughProjector() = runTest(UnconfinedTestDispatcher()) {
        commitBits(localAccount, setOf(AccessBit.READ, AccessBit.PIN))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val target = MessageId(Uuid.random())

        val result = service.pin(roomId, target, add = true)

        assertEquals(Outcome.Published, result)
        assertEquals(listOf(Triple(roomId, target, MarkOp.ADD)), roomEvents.pins)
    }

    @Test
    fun setTyping_withWrite_announcesToTheRoom() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        service.setTyping(roomId, true)
        advanceUntilIdle()

        assertEquals(listOf(roomId), router.typingRooms)
        service.setTyping(roomId, false)
    }

    @Test
    fun setTyping_withoutWrite_announcesNothing() = runTest(UnconfinedTestDispatcher()) {
        commitBits(localAccount, setOf(AccessBit.READ, AccessBit.REACT))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        service.setTyping(roomId, true)
        advanceUntilIdle()

        assertTrue(router.typingRooms.isEmpty())
    }

    @Test
    fun typingIndicator_fromSenderWithoutWrite_isDropped() = runTest(UnconfinedTestDispatcher()) {
        commitBits(remoteAccount, setOf(AccessBit.READ, AccessBit.REACT))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        router.emitTyping(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)

        assertTrue(service.typingState.value[roomId].isNullOrEmpty())
    }

    @Test
    fun typingIndicator_fromSenderWithWrite_isShown() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        router.emitTyping(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)

        assertEquals(setOf(remoteAccount), service.typingState.value[roomId])
    }

    // --- call log lines (docs/modules/av/design.md §6.2) ---------------------------------------------------------

    private fun remoteCall(
        change: CallChange,
        boundary: Boolean,
        tick: Long,
        prev: List<MessageId> = emptyList(),
        sender: AccountId = remoteAccount,
    ): DagPayload.Call = DagPayload.Call(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = sender,
        prevIds = prev,
        createdAt = epochSeconds(tick),
        change = change,
        boundary = boundary,
        authorDeviceId = PeerId("test-device"),
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
    )

    /** Stores a verified `Call` node directly, the way [seedText] stores a text. */
    private suspend fun seedCall(
        change: CallChange,
        boundary: Boolean,
        tick: Long,
        prev: List<MessageId> = emptyList(),
    ): DagPayload.Call {
        val msg = remoteCall(change, boundary, tick, prev)
        messageRepo.insert(
            payload = msg,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return msg
    }

    private fun RoomMessageWindow.callLines(): List<MessageDisplayItem.Call> =
        displayItems.value.filterIsInstance<MessageDisplayItem.Call>()

    @Test
    fun openRoom_withCallNodes_showsCallLinesInOrderWithMessages() = runTest(UnconfinedTestDispatcher()) {
        val text = seedText(remoteAccount, "hello", tick = 5L)
        val joined = seedCall(CallChange.JOINED, boundary = true, tick = 10L, prev = listOf(text.messageId))
        seedCall(CallChange.LEFT, boundary = true, tick = 25L, prev = listOf(joined.messageId))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(3, items.size)
        assertIs<MessageDisplayItem.Text>(items[0])
        val opener = assertIs<MessageDisplayItem.Call>(items[1])
        assertEquals(remoteAccount, opener.accountId)
        assertEquals(PeerId("test-device"), opener.device)
        assertEquals(CallChange.JOINED, opener.change)
        assertTrue(opener.boundary)
        val closing = assertIs<MessageDisplayItem.Call>(items[2])
        assertEquals(CallChange.LEFT, closing.change)
        assertTrue(closing.boundary)
        assertEquals(listOf(opener, closing), window.calls.value)
        window.close()
    }

    private suspend fun seedOpaque(node: DagPayload.Opaque) {
        messageRepo.insert(
            payload = node,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
    }

    @Test
    fun openRoom_opaqueNodeThatIsNotText_mapsToNoDisplayItem() = runTest(UnconfinedTestDispatcher()) {
        val opaqueCall = DagPayload.decode(
            remoteCall(CallChange.JOINED, boundary = true, tick = 10L).encodeNode(
                bodyVersion = 2,
                body = byteArrayOf(0, 0)
            ),
        )
        assertIs<DagPayload.Opaque>(opaqueCall)
        seedOpaque(opaqueCall)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        assertTrue(window.displayItems.value.isEmpty())
        assertTrue(window.calls.value.isEmpty())
        window.close()
    }

    @Test
    fun openRoom_opaqueText_mapsToAnUnreadableItem() = runTest(UnconfinedTestDispatcher()) {
        val text = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            prevIds = emptyList(),
            createdAt = epochSeconds(10L),
            text = "unused",
            authorDeviceId = PeerId("test-device"),
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        val opaqueText = DagPayload.decode(text.encodeNode(bodyVersion = 2, body = byteArrayOf(9)))
        assertIs<DagPayload.Opaque>(opaqueText)
        seedOpaque(opaqueText)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()

        val item = assertIs<MessageDisplayItem.Unreadable>(window.displayItems.value.single())
        assertEquals(text.messageId, item.messageId)
        window.close()
    }

    @Test
    fun incomingCallNode_appearsInDisplayItemsAndInCalls() = runTest(UnconfinedTestDispatcher()) {
        val joined = seedCall(CallChange.JOINED, boundary = true, tick = 10L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()
        assertEquals(1, window.calls.value.size)

        router.emitIncoming(remoteCall(CallChange.LEFT, boundary = true, tick = 25L, prev = listOf(joined.messageId)))
        advanceUntilIdle()

        val lines = window.callLines()
        assertEquals(2, lines.size)
        assertEquals(CallChange.LEFT, lines[1].change)
        assertEquals(lines, window.calls.value)
        window.close()
    }

    @Test
    fun localCallNode_appearsInTheWindow() = runTest(UnconfinedTestDispatcher()) {
        val localCallNodes = MutableSharedFlow<DagPayload.Call>(extraBufferCapacity = 64)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline, localCallNodes = localCallNodes)
        startStack(this, pipeline, service)
        val window = service.openRoom(roomId, initialPageSize = 100)
        advanceUntilIdle()
        assertTrue(window.displayItems.value.isEmpty())

        val node = dagEngine.append(roomId, MessageDraft.Call(CallChange.JOINED, boundary = true)) as DagPayload.Call
        localCallNodes.emit(node)
        advanceUntilIdle()

        val line = assertIs<MessageDisplayItem.Call>(window.displayItems.value.single())
        assertEquals(node.messageId, line.messageId)
        assertEquals(localAccount, line.accountId)
        assertEquals(CallChange.JOINED, line.change)
        assertTrue(line.boundary)
        assertEquals(listOf(line), window.calls.value)
        window.close()
    }

    @Test
    fun callNodes_neverRaiseIncomingEvents_orBecomePreviews() = runTest(UnconfinedTestDispatcher()) {
        val text = seedText(remoteAccount, "latest text", tick = 5L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        router.emitIncoming(remoteCall(CallChange.JOINED, boundary = true, tick = 10L, prev = listOf(text.messageId)))
        advanceUntilIdle()

        assertTrue(received.isEmpty())
        val preview = service.roomPreview(roomId)
        assertNotNull(preview)
        assertEquals("latest text", assertIs<MessageDisplayItem.Text>(preview.item).text)
        collectorJob.cancel()
    }

    @Test
    fun roomPreview_callOnlyRoom_isNull() = runTest(UnconfinedTestDispatcher()) {
        val joined = seedCall(CallChange.JOINED, boundary = true, tick = 10L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val received = mutableListOf<MessageEvent>()
        val collectorJob = backgroundScope.launch { service.messageEvents.collect { received.add(it) } }
        advanceUntilIdle()

        router.emitIncoming(remoteCall(CallChange.LEFT, boundary = true, tick = 25L, prev = listOf(joined.messageId)))
        advanceUntilIdle()

        assertTrue(received.isEmpty())
        assertNull(service.roomPreview(roomId))
        collectorJob.cancel()
    }

    @Test
    fun threadWindow_neverShowsCallLines() = runTest(UnconfinedTestDispatcher()) {
        val root = seedText(remoteAccount, "root", tick = 1L)
        seedText(remoteAccount, "reply", tick = 2L, threadRoot = root.messageId)
        val joined = seedCall(CallChange.JOINED, boundary = true, tick = 3L, prev = listOf(root.messageId))
        seedCall(CallChange.LEFT, boundary = true, tick = 4L, prev = listOf(joined.messageId))
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val main = service.openRoom(roomId, initialPageSize = 100)
        val thread = service.openThread(roomId, root.messageId, initialPageSize = 100)
        advanceUntilIdle()

        // The main chat does carry the call, so the thread's empty call list is not vacuous.
        assertEquals(2, main.calls.value.size)
        assertTrue(thread.calls.value.isEmpty())
        assertTrue(thread.displayItems.value.none { it is MessageDisplayItem.Call })
        assertEquals(listOf("reply"), thread.displayItems.value.map { assertIs<MessageDisplayItem.Text>(it).text })
        main.close()
        thread.close()
    }

    private suspend fun seedMark(payload: DagPayload) {
        messageRepo.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )
    }

    private suspend fun seedReaction(
        sender: AccountId,
        target: MessageId,
        key: String,
        tick: Long,
        op: MarkOp = MarkOp.ADD,
    ): DagPayload.Reaction =
        DagPayload.Reaction(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = sender,
            authorDeviceId = PeerId("test-device"),
            prevIds = listOf(target),
            createdAt = epochSeconds(tick),
            target = target,
            key = key,
            op = op,
        ).also { seedMark(it) }

    private suspend fun seedPin(sender: AccountId, target: MessageId, tick: Long): DagPayload.Pin =
        DagPayload.Pin(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = sender,
            authorDeviceId = PeerId("test-device"),
            prevIds = listOf(target),
            createdAt = epochSeconds(tick),
            target = target,
            op = MarkOp.ADD,
        ).also { seedMark(it) }

    @Test
    fun react_member_appendsAndFansOut() = runTest(UnconfinedTestDispatcher()) {
        val target = seedText(remoteAccount, "hi", tick = 1L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.react(roomId, target.messageId, "+1", add = true)

        assertEquals(Outcome.Published, result)
        val reaction =
            messageRepo.findAllInRoom(roomId).map { it.payload }.filterIsInstance<DagPayload.Reaction>().single()
        assertEquals(target.messageId, reaction.target)
        assertEquals("+1", reaction.key)
        assertEquals(MarkOp.ADD, reaction.op)
        assertEquals(setOf(localAccount, remoteAccount), router.sentTargets.toSet())
    }

    @Test
    fun react_member_wakesNobody() = runTest(UnconfinedTestDispatcher()) {
        val target = seedText(remoteAccount, "hi", tick = 1L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        service.react(roomId, target.messageId, "+1", add = true)

        assertEquals(setOf(localAccount, remoteAccount), router.sentTargets.toSet())
        assertTrue(router.wakeTargets.isEmpty())
    }

    @Test
    fun react_removedMember_isRefusedNotMember() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.removeMember(roomId, localAccount)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.react(roomId, MessageId(Uuid.random()), "+1", add = true)

        assertEquals(Outcome.Refused(SendRefusal.NotMember), result)
        assertTrue(messageRepo.byId.isEmpty())
        assertTrue(router.sentTargets.isEmpty())
    }

    @Test
    fun react_keyOver64Bytes_isRefusedTooLarge() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.react(roomId, MessageId(Uuid.random()), "x".repeat(65), add = true)

        assertEquals(Outcome.Refused(SendRefusal.TooLarge), result)
        assertTrue(messageRepo.byId.isEmpty())
    }

    @Test
    fun pin_nonAdmin_isRefusedNotPermitted() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.pin(roomId, MessageId(Uuid.random()), add = true)

        assertEquals(Outcome.Refused(SendRefusal.NotPermitted), result)
        assertTrue(roomEvents.pins.isEmpty())
        assertTrue(messageRepo.byId.isEmpty())
        assertTrue(router.sentTargets.isEmpty())
    }

    @Test
    fun pin_admin_publishesThroughProjector() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.upsertMember(roomId, localAccount, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE, null)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val target = MessageId(Uuid.random())

        val result = service.pin(roomId, target, add = false)

        assertEquals(Outcome.Published, result)
        assertEquals(listOf(Triple(roomId, target, MarkOp.REMOVE)), roomEvents.pins)
    }

    @Test
    fun openRoom_page_carriesReactionSummaries() = runTest(UnconfinedTestDispatcher()) {
        val target = seedText(remoteAccount, "hi", tick = 1L)
        seedReaction(remoteAccount, target.messageId, "+1", tick = 2L)
        seedReaction(localAccount, target.messageId, "+1", tick = 3L)
        seedReaction(remoteAccount, target.messageId, "heart", tick = 4L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()

        val item = window.displayItems.value.single() as MessageDisplayItem.Text
        assertEquals(
            listOf(
                ReactionSummary("+1", listOf(remoteAccount, localAccount), includesMe = true),
                ReactionSummary("heart", listOf(remoteAccount), includesMe = false),
            ),
            item.reactions,
        )
        assertFalse(item.pinned)
        window.close()
    }

    @Test
    fun window_reactionIngest_updatesTargetItem() = runTest(UnconfinedTestDispatcher()) {
        val target = seedText(localAccount, "hi", tick = 1L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()
        assertTrue((window.displayItems.value.single() as MessageDisplayItem.Text).reactions.isEmpty())

        val reaction = DagPayload.Reaction(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = PeerId("test-device"),
            prevIds = listOf(target.messageId),
            createdAt = epochSeconds(1_000_500L),
            target = target.messageId,
            key = "+1",
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        router.emitIncoming(reaction)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        assertEquals(
            listOf(ReactionSummary("+1", listOf(remoteAccount), includesMe = false)),
            (items.single() as MessageDisplayItem.Text).reactions,
        )
        window.close()
    }

    @Test
    fun window_authorizationChanged_updatesPinnedFlag() = runTest(UnconfinedTestDispatcher()) {
        val target = seedText(remoteAccount, "hi", tick = 1L)
        val pin = seedPin(localAccount, target.messageId, tick = 2L)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()
        assertFalse((window.displayItems.value.single() as MessageDisplayItem.Text).pinned)

        messageRepo.updateAuthorization(listOf(pin.messageId), MessageAuthorization.VALID)
        roomEvents.stateChanges.emit(RoomStateChange.AuthorizationChanged(roomId))
        advanceUntilIdle()

        assertTrue((window.displayItems.value.single() as MessageDisplayItem.Text).pinned)
        window.close()
    }

    @Test
    fun pinsChanged_authorizationChanged_emitsTheRoom() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)
        val changed = mutableListOf<RoomId>()
        val collector = backgroundScope.launch { service.pinsChanged.collect { changed += it } }

        roomEvents.stateChanges.emit(RoomStateChange.AuthorizationChanged(roomId))
        advanceUntilIdle()

        assertEquals(listOf(roomId), changed)
        collector.cancel()
    }

    @Test
    fun pinned_listsOnlyValidPins() = runTest(UnconfinedTestDispatcher()) {
        val first = seedText(remoteAccount, "first", tick = 1L)
        val second = seedText(remoteAccount, "second", tick = 2L)
        val third = seedText(remoteAccount, "third", tick = 3L)
        val validPin = seedPin(localAccount, third.messageId, tick = 4L)
        seedPin(remoteAccount, second.messageId, tick = 5L)
        val olderValidPin = seedPin(localAccount, first.messageId, tick = 6L)
        messageRepo.updateAuthorization(listOf(validPin.messageId, olderValidPin.messageId), MessageAuthorization.VALID)
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val pinned = service.pinned(roomId)

        assertEquals(listOf("third", "first"), pinned.map { (it as MessageDisplayItem.Text).text })
        assertTrue(pinned.all { (it as MessageDisplayItem.Text).pinned })
    }
}

/* ---------- fakes (pure Kotlin, commonTest-safe) ---------- */

private class FakeCausalHoldRepository(
    private val messageRepo: FakeMessageRepository,
) : CausalHoldRepository {
    private val rows = mutableListOf<Gap>()

    override suspend fun insert(
        gapId: Uuid,
        missingPrevId: MessageId,
        orphanedMessageId: MessageId,
        detectedTimestamp: Instant
    ) {
        rows.add(Gap(gapId, missingPrevId, orphanedMessageId, detectedTimestamp))
    }

    override suspend fun findByMissingPrevId(missingPrevId: MessageId): List<Gap> =
        rows.filter { it.missingPrevId == missingPrevId }

    override suspend fun findByRoom(roomId: RoomId): List<Gap> =
        // Mirror the SQL JOIN: causal_hold belongs to the room of its orphaned message.
        rows.filter { row ->
            messageRepo.findById(row.orphanedMessageId)?.payload?.roomId == roomId
        }

    override suspend fun findAll(): List<Gap> = rows.toList()

    override suspend fun countByOrphan(orphanedMessageId: MessageId): Long =
        rows.count { it.orphanedMessageId == orphanedMessageId }.toLong()

    override suspend fun deleteByMissingPrevId(missingPrevId: MessageId) {
        rows.removeAll { it.missingPrevId == missingPrevId }
    }

    override suspend fun deleteByOrphanedMessageId(orphanedMessageId: MessageId) {
        rows.removeAll { it.orphanedMessageId == orphanedMessageId }
    }
}

private class FakeIdentityResolver(
    private val localAccountId: AccountId,
    private val localDeviceId: PeerId = PeerId("local-device-id"),
) : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = error("not used")
    override suspend fun getLocalAccountIdentity(): AccountIdentity = error("not used")
    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? = IdentityStatus.ACTIVE
    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? = error("not used")
    override suspend fun localDeviceSigningKey(): SigningPrivateKey = error("not used")

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey = error("not used")
    override suspend fun localAccountSigningKey(): SigningPrivateKey = error("not used")
    override suspend fun getLocalDeviceId(): PeerId = localDeviceId
    override suspend fun getLocalAccountId(): AccountId = localAccountId
    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity = error("not used")
    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? = error("not used")
    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> = error("not used")
    fun getAllPeers(): List<PeerId> = error("not used")
    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole = DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? = error("not used")
    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) = error("not used")
    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle =
        error("not used")

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        error("not used")

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? = error("not used")

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllPeers().filter { getDeviceStatus(it) != IdentityStatus.BANNED }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }


    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = null
    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = emptyList()
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = null
}

private class FakeOutgoingAttachments(
    /** One scripted result per picked file, in input order; may report progress while it works. */
    var prepareResult: suspend (
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ) -> List<PrepareResult> = { files, _ -> files.map { PrepareResult.Prepared(preparedAttachment(it)) } },
    /** Runs at the start of [startPushes], so a test can record the push's place in the send. */
    var onStartPushes: (() -> Unit)? = null,
) : OutgoingAttachments {
    val pushed = mutableListOf<Pair<FileId, AccountId>>()
    val released = mutableListOf<List<MessageAttachment>>()
    val confirmed = mutableListOf<List<MessageAttachment>>()

    /** Every interface call: the service owns neither the startup pass nor a tmp cleanup job. */
    val calls = mutableListOf<String>()

    /** Number of [prepare] calls; the frame check must happen before any import. */
    var prepareCalls = 0
        private set

    override fun start(scope: CoroutineScope) {
        calls += "start"
    }

    override fun estimatedEncodedBytes(files: List<PickedFile>): Int =
        files.sumOf { file -> MessageAttachment.encodedSizeFor(file.fileName, file.mimeType, hasPixelSize = false) }

    override suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (index: Int, hashedBytes: Long, totalBytes: Long) -> Unit,
    ): List<PrepareResult> {
        calls += "prepare"
        prepareCalls++
        return prepareResult(files, onProgress).also { results ->
            results.forEachIndexed { index, result ->
                if (result is PrepareResult.Prepared) {
                    val total = result.attachment.totalBytes
                    onProgress(index, total, total)
                }
            }
        }
    }

    override suspend fun release(attachments: List<MessageAttachment>) {
        calls += "release"
        released += attachments
    }

    override suspend fun startPushes(fileIds: Collection<FileId>, members: Collection<AccountId>) {
        calls += "startPushes"
        onStartPushes?.invoke()
        // Like the real service, hand every attachment to the carrier; the router no-ops a
        // large file's push (pull-only) above the network's small-file limit.
        for (fileId in fileIds) {
            for (m in members) pushed += fileId to m
        }
    }

    override suspend fun confirm(attachments: List<MessageAttachment>) {
        calls += "confirm"
        confirmed += attachments
    }
}

private fun preparedAttachment(picked: PickedFile, totalBytes: Long = 1024L) = MessageAttachment(
    FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
    picked.fileName, picked.mimeType, totalBytes,
)

private class RecordingRouter {
    private val _incomingMessages = MutableSharedFlow<DagPayload>(extraBufferCapacity = 64)
    private val _typingIndicators = MutableSharedFlow<TypingIndicatorEvent>(extraBufferCapacity = 64)
    val sentTargets = mutableListOf<AccountId>()

    /** The rooms typing indicators were announced in, in order. */
    val typingRooms = mutableListOf<RoomId>()

    /** Runs on every text fan-out send, so a test can record the send's place in the sequence. */
    var onSendMessage: ((AccountId) -> Unit)? = null

    /** The targets of the sends that asked the router to wake offline devices, in order. */
    val wakeTargets = mutableListOf<AccountId>()

    val messages: MessageCarrier = object : NoopMessageCarrier() {
        override val incomingMessages: Flow<DagPayload> = _incomingMessages.asSharedFlow()
        override val typingIndicators: Flow<TypingIndicatorEvent> = _typingIndicators.asSharedFlow()

        override suspend fun sendMessage(
            target: AccountId,
            payload: DagPayload,
            audience: Audience,
            wakePhones: Boolean,
        ): AccountPushReport {
            onSendMessage?.invoke(target)
            sentTargets.add(target)
            if (wakePhones) wakeTargets.add(target)
            return super.sendMessage(target, payload, audience, wakePhones)
        }

        override suspend fun sendTypingIndicator(targets: Collection<AccountId>, roomId: RoomId, interval: Duration) {
            typingRooms.add(roomId)
        }
    }
    suspend fun emitIncoming(payload: DagPayload) {
        _incomingMessages.emit(payload)
    }

    suspend fun emitTyping(event: TypingIndicatorEvent) {
        _typingIndicators.emit(event)
    }
}

private class FakeSignatureProvider : SignatureProvider {
    override suspend fun sign(message: ByteArray): ByteArray = byteArrayOf(0x01, 0x02, 0x03)

    override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean = true

    override suspend fun verifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean = true
}

private class RecordingRoomEventProjector : NoopRoomEventProjector() {
    override val stateChanges = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 64)
    val pins = mutableListOf<Triple<RoomId, MessageId, MarkOp>>()

    override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp): MessageId {
        pins += Triple(roomId, target, op)
        return MessageId(Uuid.random())
    }
}
