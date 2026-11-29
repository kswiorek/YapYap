package org.yapyap.orchestrator.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.pipeline.DefaultInboundMessagePipeline
import org.yapyap.orchestrator.runtime.message.DefaultMessagingService
import org.yapyap.orchestrator.runtime.message.FanoutReport
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.Gap
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.DeviceDirectory
import org.yapyap.routing.router.DeviceRouteStore
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.TypingIndicatorEvent
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryMessageDeliveryRepository
import org.yapyap.testfixtures.NoopMessageCarrier
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
        roomMembershipRepo = FakeRoomRepository(mutableMapOf(roomId to listOf(localAccount, remoteAccount)))
        messageRepo.roomRepository = roomMembershipRepo
        dagEngine = DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = causalHoldRepo,
            roomRepository = roomMembershipRepo,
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
        outgoingAttachments: OutgoingAttachments = FakeOutgoingAttachments(),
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
            maxTextBytes = MutableStateFlow(maxTextMessageBytes),
            orchestratorConfig = MutableStateFlow(OrchestratorConfig()),
            outgoingAttachments = outgoingAttachments,
        )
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
    }

    @Test
    fun sendMessage_withPickedFiles_importsPublishesAndPushesSmallFiles() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files ->
                PrepareResult.Ready(files.map { f ->
                    DagPayload.Attachment(
                        FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                        f.fileName, f.mimeType, 1024L,
                    )
                })
            },
        )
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

        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertTrue(service.preparingSends.value.isEmpty(), "preparing cleared after land")
        // The message carries the imported attachment.
        val stored = messageRepo.findAllInRoom(roomId).map { it.payload }.single()
        val attachments = (stored as DagPayload.Text).attachments
        assertEquals(1, attachments.size)
        assertEquals("photo.jpg", attachments.single().fileName)
        assertEquals(1024L, attachments.single().totalBytes)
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
            prepareResult = { files ->
                PrepareResult.Ready(files.map { f ->
                    DagPayload.Attachment(
                        FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                        f.fileName, f.mimeType, 100L * 1024 * 1024,
                    )
                })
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
            prepareResult = { files ->
                PrepareResult.Ready(files.map { f ->
                    DagPayload.Attachment(
                        FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                        f.fileName, f.mimeType, 1024L,
                    )
                })
            },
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
    fun sendMessage_tooManyAttachments_refusesBeforeAnyImport() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        var prepared = false
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = {
                prepared = true
                PrepareResult.Ready(emptyList())
            },
        )
        val service = newService(pipeline, outgoingAttachments = outgoingAttachments)
        startStack(this, pipeline, service)

        val tooMany = List(DagPayload.Attachment.MAX_ATTACHMENTS + 1) {
            PickedFile("f$it.bin", null, FileSource.LocalPath(Path("/tmp/f$it.bin")), keepCopy = true)
        }
        val result = service.sendMessage(roomId, Message("too many", pickedFiles = tooMany))

        assertIs<SendMessageResult.Refused>(result)
        assertEquals(SendRefusal.TooLarge, result.reason)
        assertFalse(prepared, "count checked before any import")
    }

    @Test
    fun sendMessage_failedAppend_releasesOrphanCopy() = runTest(UnconfinedTestDispatcher()) {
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
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files ->
                PrepareResult.Ready(files.map { f ->
                    DagPayload.Attachment(
                        FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                        f.fileName, f.mimeType, 1024L,
                    )
                })
            },
        )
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
        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        assertEquals(1, outgoingAttachments.released.size, "failed append releases the imported copy")
        assertEquals(1, messageRepo.byId.size, "nothing appended")
    }

    @Test
    fun sendMessage_unreadableFile_isRefusalNotException() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { PrepareResult.Refused(SendRefusal.FileUnreadable) },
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
        assertIs<SendMessageResult.Preparing>(result)
        advanceUntilIdle()
        // Failed prepares surface briefly with an error, then clear; either way no message lands.
        assertEquals(before, messageRepo.byId.size, "unreadable file never appends")
    }

    @Test
    fun sendMessage_returnsBeforeHashEnds_messageAppearsOnceHashFinishes() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        var releaseHash: (() -> Unit)? = null
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { files ->
                // Simulate slow hashing: wait until the test releases it.
                kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    releaseHash = {
                        cont.resume(PrepareResult.Ready(files.map { f ->
                            DagPayload.Attachment(
                                FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                                f.fileName, f.mimeType, 1024L,
                            )
                        })) { _, _, _ -> }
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
        // Returns before hashing ends: no message yet, preparing visible.
        assertEquals(before, messageRepo.byId.size)
        assertNotNull(service.preparingSends.value[preparing.sendId])

        releaseHash?.invoke()
        advanceUntilIdle()
        assertEquals(before + 1, messageRepo.byId.size, "message appears once hashing finishes")
        assertNull(service.preparingSends.value[preparing.sendId])
    }

    @Test
    fun sendMessage_cancelMidHash_leavesNoCopy() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val outgoingAttachments = FakeOutgoingAttachments(
            prepareResult = { _ ->
                kotlinx.coroutines.delay(10_000.milliseconds)
                PrepareResult.Ready(emptyList())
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
        service.cancelPreparingSend(preparing.sendId)
        advanceUntilIdle()
        assertEquals(before, messageRepo.byId.size, "cancelled send never lands")
        assertNull(service.preparingSends.value[preparing.sendId])
        assertTrue(outgoingAttachments.released.isEmpty(), "nothing to release: prepare never finished")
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
    fun sendTextMessage_toEmptyRoom_returnsSuccessWithZeroPeers() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.members[roomId] = emptyList()
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val result = service.sendMessage(roomId, Message("no peers here"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        assertEquals(FanoutReport(membersTotal = 0, membersQueued = 0, membersPullOnly = 0), sent.fanout)
        assertEquals(0, router.sentTargets.size)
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
    fun incomingMessage_emitsSignal_onlyFromOthers() = runTest(UnconfinedTestDispatcher()) {
        val pipeline = DefaultInboundMessagePipeline(router.messages, dagEngine)
        val service = newService(pipeline)
        startStack(this, pipeline, service)

        val msg1Uuid = MessageId(Uuid.random())
        val msg2Uuid = MessageId(Uuid.random())

        val received = mutableListOf<IncomingMessageEvent>()
        val collectorJob = backgroundScope.launch { service.incomingMessageEvents.collect { received.add(it) } }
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

        // From self → no event.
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
        assertTrue(received.isEmpty())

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

        val received = mutableListOf<IncomingMessageEvent>()
        val collectorJob = backgroundScope.launch { service.incomingMessageEvents.collect { received.add(it) } }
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
        val received = mutableListOf<IncomingMessageEvent>()
        val collectorJob = backgroundScope.launch { service.incomingMessageEvents.collect { received.add(it) } }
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
        val received = mutableListOf<IncomingMessageEvent>()
        val collectorJob = backgroundScope.launch { service.incomingMessageEvents.collect { received.add(it) } }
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
    // roomPreview (docs/room events.md §3: latest *visible* message)
    // ------------------------------------------------------------------

    private suspend fun seedText(
        sender: AccountId,
        text: String,
        tick: Long,
        state: VerificationState = VerificationState.VERIFIED,
    ): DagPayload.Text {
        val msg = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = sender,
            prevIds = emptyList(),
            createdAt = epochSeconds(tick),
            text = text,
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
            messageRepo.insertParent(lateParent.messageId, era.messageId)
            assertFalse(messageRepo.isRenderable(roomId, orphan.messageId))
            assertFalse(messageRepo.isRenderable(roomId, lateParent.messageId))

            // Re-add reveals everything again — nothing was lost.
            roomMembershipRepo.statuses[roomId to remoteAccount] = RoomMemberStatus.ACTIVE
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

        roomMembershipRepo.statuses[roomId to remoteAccount] = RoomMemberStatus.ACTIVE

        assertEquals("post removal", ((service.roomPreview(roomId)!!.item) as MessageDisplayItem.Text).text)
    }

    /**
     * Seeds a text message with explicit parent edges (the engine records edges
     * separately from the row; direct repo inserts must do the same).
     */
    private suspend fun seedLinkedText(
        sender: AccountId,
        text: String,
        tick: Long,
        parents: List<MessageId>,
    ): DagPayload.Text {
        val msg = seedText(sender, text, tick)
        for (parent in parents) messageRepo.insertParent(msg.messageId, parent)
        return msg
    }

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
        for (parent in parents) messageRepo.insertParent(removal.messageId, parent)
        roomMembershipRepo.statuses[roomId to target] = RoomMemberStatus.REMOVED
        roomMembershipRepo.removalNodes[roomId to target] = removal.messageId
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
        roomMembershipRepo.members[roomId] = listOf(localAccount, remoteAccount, latecomer)

        val preview = service.roomPreview(roomId)
        assertNotNull(preview)
        val item = preview.item
        assertTrue(item is MessageDisplayItem.Text)
        assertEquals("i was here all along", item.text)
    }

    @Test
    fun sendTextMessage_fanOut_skipsRemovedMembers() = runTest(UnconfinedTestDispatcher()) {
        roomMembershipRepo.statuses[roomId to remoteAccount] = RoomMemberStatus.REMOVED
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
        roomMembershipRepo.statuses[roomId to localAccount] = RoomMemberStatus.REMOVED
        roomMembershipRepo.removalNodes[roomId to localAccount] = MessageId(Uuid.random())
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
        roomMembershipRepo.statuses[roomId to remoteAccount] = RoomMemberStatus.REMOVED
        roomMembershipRepo.removalNodes[roomId to remoteAccount] = MessageId(Uuid.random())
        router.emitTyping(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())

        // A never-member's typing is ignored too.
        router.emitTyping(TypingIndicatorEvent(AccountId("msg-stranger"), roomId, 3600.seconds, clock.now()))
        advanceTimeBy(1.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())
    }
}

/* ---------- fakes (pure Kotlin, commonTest-safe) ---------- */

private class FakeRoomRepository(
    val members: MutableMap<RoomId, List<AccountId>>,
    /** Per-(room, account) status overrides; absent entries read as ACTIVE. */
    val statuses: MutableMap<Pair<RoomId, AccountId>, RoomMemberStatus> = mutableMapOf(),
    /** Defining removal node per (room, account); read on REMOVED rows. */
    val removalNodes: MutableMap<Pair<RoomId, AccountId>, MessageId> = mutableMapOf(),
) : RoomRepository {
    override suspend fun membersOfRoom(roomId: RoomId): List<AccountId> =
        // Mirror the ACTIVE-only access read.
        members[roomId].orEmpty().filter { statuses[roomId to it] != RoomMemberStatus.REMOVED }

    override suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember> {
        val accounts = (members[roomId].orEmpty() + statuses.keys.filter { it.first == roomId }.map { it.second })
            .toSet()
        return accounts.map { account ->
            RoomMember(
                account,
                RoomMemberRole.MEMBER,
                statuses[roomId to account] ?: RoomMemberStatus.ACTIVE,
                removalNodes[roomId to account],
            )
        }
    }

    override suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember? {
        // Mirror production: a committed member row exists for listed members
        // (absent status overrides read as ACTIVE); strangers have no row.
        if (accountId !in members[roomId].orEmpty() && (roomId to accountId) !in statuses) return null
        return RoomMember(
            accountId,
            RoomMemberRole.MEMBER,
            statuses[roomId to accountId] ?: RoomMemberStatus.ACTIVE,
            removalNodes[roomId to accountId],
        )
    }

    override suspend fun roomsOfPeer(peerId: PeerId): List<RoomId> = members.keys.toList()

    override suspend fun roomsOfAccount(accountId: AccountId): List<RoomId> =
        members.filter { (room, accounts) ->
            accountId in accounts && statuses[room to accountId] != RoomMemberStatus.REMOVED
        }.keys.toList()

    override suspend fun ensureRoomExists(roomId: RoomId, type: RoomType, name: String) = Unit

    override suspend fun upsertMember(
        roomId: RoomId,
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId?,
    ) = Unit

    override suspend fun removeMember(roomId: RoomId, accountId: AccountId) = Unit

    override suspend fun allChatRoomIds(): List<RoomId> = members.keys.toList()

    override suspend fun roomOf(roomId: RoomId): Room? = null

    override suspend fun mergeRoomFromGenesis(roomId: RoomId, name: String, type: RoomType, spaceId: String?) = Unit

    override suspend fun removeRoomMembersNotIn(roomId: RoomId, keep: Collection<AccountId>) = Unit
}

private class FakeMessageRepository : MessageRepository {
    val byId = mutableMapOf<MessageId, StoredMessage>()

    private val parentIds = mutableMapOf<MessageId, MutableList<MessageId>>()

    /** Wired in setup to the room membership fake (the renderable queries join membership). */
    var roomRepository: FakeRoomRepository? = null

    override suspend fun insert(
        payload: DagPayload,
        isOrphaned: Boolean,
        ancestryComplete: Boolean,
        verificationState: VerificationState,
    ): Boolean {
        if (byId.containsKey(payload.messageId)) {
            // INSERT OR IGNORE semantics.
            return true
        }
        byId[payload.messageId] = StoredMessage(payload, isOrphaned, verificationState, ancestryComplete)
        return true
    }


    override suspend fun findMessageIdsByFileId(fileId: FileId): List<MessageId> = emptyList()


    override suspend fun findById(messageId: MessageId): StoredMessage? = byId[messageId]

    override suspend fun findRoomFrontier(roomId: RoomId): List<StoredMessage> {
        // Mirror selectRoomFrontier (VERIFIED-only chainability).
        val chainable = byId.values.filter {
            it.payload.roomId == roomId && it.ancestryComplete && it.verificationState == VerificationState.VERIFIED
        }
        val referenced = chainable
            .flatMap { child -> parentIds[child.payload.messageId].orEmpty() }
            .toSet()
        return chainable.filter { it.payload.messageId !in referenced }
    }

    override suspend fun findParents(messageId: MessageId): List<MessageId> =
        parentIds[messageId].orEmpty().toList()

    override suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean {
        if (messageId == of) return true
        val visited = HashSet<MessageId>()
        val queue = ArrayDeque<MessageId>()
        visited.add(of)
        queue.add(of)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val storedParents = parentIds[id]
            val payloadParents = byId[id]?.payload?.prevIds.orEmpty()
            val parents =
                if (storedParents != null) (storedParents + payloadParents).toSet() else payloadParents.toSet()
            for (parent in parents) {
                if (parent == messageId) return true
                if (visited.add(parent)) queue.add(parent)
            }
        }
        return false
    }

    override suspend fun insertParent(messageId: MessageId, parentId: MessageId) {
        parentIds.getOrPut(messageId) { mutableListOf() }.add(parentId)
    }

    override suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage> =
        byId.values.filter { row ->
            row.payload.roomId == roomId && parentId in parentIds[row.payload.messageId].orEmpty()
        }

    override suspend fun findMessagesInRoomPageDesc(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> {
        val all = byId.values
            .filter { it.payload.roomId == roomId && it.verificationState != VerificationState.REJECTED }
            .sortedWith(
                compareByDescending<StoredMessage> { it.payload.createdAt }
                    .thenByDescending { it.payload.messageId }
            )
        val filtered = if (cursor == null) {
            all
        } else {
            // Strictly older than the cursor row (both key sub-comparisons).
            all.filter { row ->
                val rowCreated = row.payload.createdAt
                val rowId = row.payload.messageId
                rowCreated < cursor.createdAt ||
                        (rowCreated == cursor.createdAt && rowId < cursor.messageId)
            }
        }
        return filtered.take(limit)
    }

    override suspend fun findAllInRoom(roomId: RoomId): List<StoredMessage> =
        byId.values
            .filter { it.payload.roomId == roomId }
            .sortedWith(
                compareByDescending<StoredMessage> { it.payload.createdAt }
                    .thenByDescending { it.payload.messageId }
            )

    override suspend fun renderableMessagesInRoom(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> {
        val all = byId.values
            .filter { row ->
                row.payload.roomId == roomId &&
                        row.verificationState != VerificationState.REJECTED &&
                        isVisible(roomId, row.payload.senderAccountId, row.payload.messageId)
            }
            .sortedWith(
                compareByDescending<StoredMessage> { it.payload.createdAt }
                    .thenByDescending { it.payload.messageId }
            )
        val filtered = if (cursor == null) {
            all
        } else {
            all.filter { row ->
                val rowCreated = row.payload.createdAt
                val rowId = row.payload.messageId
                rowCreated < cursor.createdAt ||
                        (rowCreated == cursor.createdAt && rowId < cursor.messageId)
            }
        }
        return filtered.take(limit)
    }

    override suspend fun isRenderable(roomId: RoomId, messageId: MessageId): Boolean {
        val row = byId[messageId] ?: return false
        if (row.payload.roomId != roomId) return false
        if (row.verificationState == VerificationState.REJECTED) return false
        return isVisible(roomId, row.payload.senderAccountId, messageId)
    }

    private suspend fun isVisible(roomId: RoomId, sender: AccountId, messageId: MessageId): Boolean {
        // Mirror the SQL visibility predicate: an ACTIVE row renders; a REMOVED
        // row renders only inside its removal node's ancestor closure (the member
        // era); no row never renders. The closure walks stored parent edges from
        // the removal node — orphans from removed authors are unreachable from a
        // chainable root, so no explicit orphan check is needed.
        val rooms = roomRepository ?: error("roomRepository must be wired for renderable queries")
        val member = rooms.memberRowOf(roomId, sender) ?: return false
        if (member.status == RoomMemberStatus.ACTIVE) return true
        val removalNode = member.removalNodeId ?: return false
        val seen = HashSet<MessageId>()
        val queue = ArrayDeque<MessageId>()
        seen.add(removalNode)
        queue.add(removalNode)
        while (queue.isNotEmpty()) {
            for (parent in parentIds[queue.removeFirst()].orEmpty()) {
                if (seen.add(parent)) queue.add(parent)
            }
        }
        return messageId in seen
    }

    override suspend fun hasMessages(roomId: RoomId): Boolean =
        byId.values.any { it.payload.roomId == roomId }

    override suspend fun updateOrphanedFlag(messageId: MessageId, isOrphaned: Boolean) {
        val row = byId[messageId] ?: return
        byId[messageId] = row.copy(isOrphaned = isOrphaned)
    }

    override suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean) {
        val row = byId[messageId] ?: return
        byId[messageId] = row.copy(ancestryComplete = complete)
    }

    override suspend fun updateVerificationState(messageId: MessageId, state: VerificationState) {
        val row = byId[messageId] ?: return
        byId[messageId] = row.copy(verificationState = state)
    }

    override suspend fun findPendingByAuthor(deviceId: PeerId): List<StoredMessage> =
        byId.values
            .filter { it.payload.authorDeviceId == deviceId && it.verificationState == VerificationState.PENDING }
            .toList()

    override suspend fun findAllPending(): List<StoredMessage> =
        byId.values.filter { it.verificationState == VerificationState.PENDING }.toList()

    override suspend fun findFoldableInRoom(roomId: RoomId): List<StoredMessage> =
        byId.values.filter {
            it.payload.roomId == roomId &&
                    it.ancestryComplete &&
                    it.verificationState == VerificationState.VERIFIED
        }
}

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
    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId): List<PeerId> = error("not used")
    fun getAllPeers(): List<PeerId> = error("not used")
    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? = error("not used")
    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) = error("not used")
    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId, signedPreKeyId: SignedPreKeyId?): PeerPreKeyBundle =
        error("not used")

    override suspend fun getCurrentLocalSignedPreKey(): LocalSignedPreKey = error("not used")
    override suspend fun resolveLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey = error("not used")

    override suspend fun getAllActiveDeviceIds(): List<PeerId> =
        getAllPeers().filter { getDeviceStatus(it) != IdentityStatus.BANNED }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it) }


    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
}

private class FakeOutgoingAttachments(
    var prepareResult: suspend (List<PickedFile>) -> PrepareResult = { files ->
        PrepareResult.Ready(files.mapIndexed { _, f ->
            DagPayload.Attachment(
                FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                f.fileName, f.mimeType, 1024L,
            )
        })
    },
    /** Runs at the start of [startPushes], so a test can record the push's place in the send. */
    var onStartPushes: (() -> Unit)? = null,
) : OutgoingAttachments {
    val pushed = mutableListOf<Pair<FileId, AccountId>>()
    val released = mutableListOf<List<DagPayload.Attachment>>()

    /** Every interface call: the service owns neither the startup pass nor a tmp cleanup job. */
    val calls = mutableListOf<String>()

    override fun start(scope: CoroutineScope) {
        calls += "start"
    }

    override suspend fun prepare(
        files: List<PickedFile>,
        onProgress: (hashedBytes: Long, totalBytes: Long) -> Unit,
    ): PrepareResult {
        calls += "prepare"
        onProgress(files.size.toLong(), files.size.toLong())
        return prepareResult(files)
    }

    override suspend fun release(attachments: List<DagPayload.Attachment>) {
        calls += "release"
        released += attachments
    }

    override suspend fun startPushes(
        attachments: List<DagPayload.Attachment>,
        members: Collection<AccountId>,
    ) {
        calls += "startPushes"
        onStartPushes?.invoke()
        // Like the real service, hand every attachment to the carrier; the router no-ops a
        // large file's push (pull-only) above the network's small-file limit.
        for ((fileId, _, _, _) in attachments) {
            for (m in members) pushed += fileId to m
        }
    }

    override suspend fun confirm(attachments: List<DagPayload.Attachment>) {
        calls += "confirm"
    }
}

private class RecordingRouter {
    private val _incomingMessages = MutableSharedFlow<DagPayload>(extraBufferCapacity = 64)
    private val _typingIndicators = MutableSharedFlow<TypingIndicatorEvent>(extraBufferCapacity = 64)
    val sentTargets = mutableListOf<AccountId>()

    /** Runs on every text fan-out send, so a test can record the send's place in the sequence. */
    var onSendMessage: ((AccountId) -> Unit)? = null

    val messages: MessageCarrier = object : NoopMessageCarrier() {
        override val incomingMessages: Flow<DagPayload> = _incomingMessages.asSharedFlow()
        override val typingIndicators: Flow<TypingIndicatorEvent> = _typingIndicators.asSharedFlow()

        override suspend fun sendMessage(target: AccountId, payload: DagPayload): AccountPushReport {
            onSendMessage?.invoke(target)
            sentTargets.add(target)
            return super.sendMessage(target, payload)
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