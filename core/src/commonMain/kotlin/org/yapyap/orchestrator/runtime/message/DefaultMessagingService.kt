package org.yapyap.orchestrator.runtime.message

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.dag.VerificationStateChange
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.orchestrator.store.MessageDeliveryRepository
import org.yapyap.orchestrator.store.MessageMark
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MessageSearchQuery
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MAX_REACTION_KEY_BYTES
import org.yapyap.protocol.envelopes.MAX_THREAD_NAME_BYTES
import org.yapyap.protocol.envelopes.MAX_THREAD_NAME_CHARS
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.MessageCarrier
import org.yapyap.routing.router.TypingIndicatorEvent
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid

internal class DefaultMessagingService(
    private val dagEngine: DagEngine,
    private val messageCarrier: MessageCarrier,
    private val pipeline: InboundMessagePipeline,
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    deliveryRepository: MessageDeliveryRepository,
    private val causalHoldRepository: CausalHoldRepository,
    private val localIdentity: LocalIdentity,
    private val maxTextBytes: StateFlow<Int>,
    private val maxContentBytes: StateFlow<Int>,
    private val orchestratorConfig: StateFlow<OrchestratorConfig>,
    private val outgoingAttachments: OutgoingAttachments,
    /** `Call` nodes this device appended; peers' arrive through the pipeline. */
    private val localCallNodes: Flow<DagPayload.Call>,
    private val roomEvents: RoomEventProjector,
) : MessagingService {

    private val incomingMessageEventFlow = MutableSharedFlow<IncomingMessageEvent>(replay = 0, extraBufferCapacity = 64)
    override val incomingMessageEvents = incomingMessageEventFlow.asSharedFlow()
    private val pinsChangedFlow = MutableSharedFlow<RoomId>(replay = 0, extraBufferCapacity = 64)
    override val pinsChanged = pinsChangedFlow.asSharedFlow()

    private val deliveryTracker =
        DeliveryTracker(messageCarrier, messageRepository, deliveryRepository, localIdentity)
    private var deliveryJobs: List<Job> = emptyList()
    override val deliveryUpdates: Flow<MessageDelivery> = deliveryTracker.updates

    override suspend fun deliveredTo(messageId: MessageId): Set<AccountId> = deliveryTracker.deliveredTo(messageId)

    override val maxTextMessageBytes: Int get() = maxTextBytes.value

    override val maxThreadNameChars: Int get() = MAX_THREAD_NAME_CHARS

    private val sends = OutgoingSends()
    override val outgoingSends: StateFlow<Map<Uuid, OutgoingSend>> = sends.sends

    /** A room's main chat ([threadRoot] null) or one of its threads. */
    private data class WindowKey(val roomId: RoomId, val threadRoot: MessageId?)

    /**
     * Map of open windows per room and thread. Guarded by [windowsMapMutex].
     */
    private val windowsMapMutex = Mutex()
    private val openWindows = mutableMapOf<WindowKey, DefaultRoomMessageWindow>()

    // --- Typing: outbound announcements -------------------------------------------------

    /** Per-room announcement loops started by [setTyping]. Guarded by [typingSendMutex]. */
    private val typingSendMutex = Mutex()
    private val typingSendJobs = mutableMapOf<RoomId, Job>()

    // --- Typing: inbound state -----------------------------------------------------------

    private data class TypingKey(val roomId: RoomId, val accountId: AccountId)

    private val _typingState = MutableStateFlow<Map<RoomId, Set<AccountId>>>(emptyMap())
    override val typingState: StateFlow<Map<RoomId, Set<AccountId>>> = _typingState.asStateFlow()

    /**
     * Idle-timeout jobs keyed by (roomId, account). Guarded by [typingTimeoutMutex]. Each
     * received indicator replaces the previous job, so the account drops out of
     * [typingState] only after ~2x the announced cadence without a refresh.
     */
    private val typingTimeoutMutex = Mutex()
    private val typingTimeoutJobs = mutableMapOf<TypingKey, Job>()

    @Volatile
    private var serviceScope: CoroutineScope? = null
    private var subscriptionJob: Job? = null
    private var verificationStateSubscriptionJob: Job? = null
    private var typingSubscriptionJob: Job? = null
    private var callJob: Job? = null
    private var roomStateJob: Job? = null

    fun start(scope: CoroutineScope) {
        check(subscriptionJob == null) { "MessagingService already started" }
        serviceScope = scope
        deliveryJobs = deliveryTracker.start(scope)
        subscriptionJob = scope.launch {
            pipeline.ingestResults.collect { result ->
                // A REJECTED message is never shown: skip both the window insert and any notification.
                if (result.verificationState == VerificationState.REJECTED) return@collect
                // Call nodes go to the main chat's call log, which places them in its items too.
                if (result.payload is DagPayload.Call) {
                    refreshCallLog(result.payload.roomId)
                    return@collect
                }
                // Marks are folded into their target's item, never shown as items of their own.
                result.payload.markTarget?.let { target ->
                    refreshMarks(result.payload.roomId, listOf(target))
                    return@collect
                }
                // Single displayability gate: payloads with no display item
                // (control-plane events) stop here.
                val item = result.payload.toDisplayItem() ?: return@collect
                // Removal-boundary display policy (docs/room events.md §3), enforced
                // in SQL: hidden rows never reach the window or the notification event.
                if (!messageRepository.isRenderable(result.payload.roomId, result.payload.messageId)) return@collect
                notifyWindowsNewItem(result, item)
                emitIncomingEventIfNeeded(result.payload, item)
            }
        }
        verificationStateSubscriptionJob = scope.launch {
            dagEngine.verificationStateChanges.collect { change ->
                if (change.toState == VerificationState.REJECTED) {
                    notifyWindowsRejected(change)
                }
                refreshMarksOfVerified(change)
            }
        }
        roomStateJob = scope.launch {
            roomEvents.stateChanges.collect { change ->
                when (change) {
                    // A pin verdict or an access change (bits, boundaries, settings) moves what the open windows
                    // may show: their marks are read again.
                    is RoomStateChange.AuthorizationChanged,
                    is RoomStateChange.AccessChanged -> {
                        refreshMarks(change.roomId, targets = null)
                        pinsChangedFlow.emit(change.roomId)
                    }

                    is RoomStateChange.RoomCommitted,
                    is RoomStateChange.MemberAdded,
                    is RoomStateChange.MemberRemoved,
                    is RoomStateChange.MemberRoleChanged,
                    is RoomStateChange.SpaceChanged -> Unit
                }
            }
        }
        callJob = scope.launch { localCallNodes.collect { refreshCallLog(it.roomId) } }
        typingSubscriptionJob = scope.launch {
            messageCarrier.typingIndicators.collect { event ->
                runCatching { onTypingIndicatorReceived(event) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.error(
                            component = LogComponent.MESSAGING,
                            event = LogEvent.TYPING_INDICATOR_RECEIVED,
                            message = "Failed to process typing indicator",
                            fields = mapOf("roomId" to event.roomId, "error" to e.toString()),
                        )
                    }
            }
        }
    }

    suspend fun stop() {
        deliveryJobs.forEach { it.cancel() }
        deliveryJobs = emptyList()
        subscriptionJob?.cancel()
        subscriptionJob?.join()  // wait for pipeline collector to finish
        verificationStateSubscriptionJob?.cancel()
        verificationStateSubscriptionJob?.join()
        typingSubscriptionJob?.cancel()
        typingSubscriptionJob?.join()
        callJob?.cancel()
        callJob = null
        roomStateJob?.cancel()
        roomStateJob?.join()
        roomStateJob = null
        sends.clear()
        typingSendMutex.withLock {
            typingSendJobs.values.forEach { it.cancel() }
            typingSendJobs.clear()
        }
        typingTimeoutMutex.withLock {
            typingTimeoutJobs.values.forEach { it.cancel() }
            typingTimeoutJobs.clear()
        }
        _typingState.value = emptyMap()
        serviceScope = null
        val windows = windowsMapMutex.withLock {
            openWindows.values.toList()  // just snapshot, no clear
        }
        for (window in windows) {
            window.close()
        }
    }

    override suspend fun setTyping(roomId: RoomId, isTyping: Boolean) {
        // Without WRITE the account has nothing to announce: its indicators would be dropped on arrival.
        if (isTyping && !canWrite(roomId)) return
        typingSendMutex.withLock {
            val existing = typingSendJobs[roomId]
            if (isTyping) {
                if (existing?.isActive == true) return  // already announcing
                val scope = serviceScope ?: error("MessagingService not started")
                typingSendJobs[roomId] = scope.launch { announceTyping(roomId) }
            } else {
                existing?.cancel()
                typingSendJobs.remove(roomId)
            }
        }
    }

    private suspend fun canWrite(roomId: RoomId): Boolean {
        val own = roomRepository.memberRowOf(roomId, localIdentity.getLocalAccountId())
        return own?.status == RoomMemberStatus.ACTIVE && AccessBit.WRITE in own.accessBits
    }

    /** A space's control room carries no content (docs/spaces/spaces.md §C.3): nothing is sent, marked or pinned there. */
    private suspend fun isControlRoom(roomId: RoomId): Boolean =
        roomRepository.roomOf(roomId)?.type == RoomType.SPACE_CONTROL

    /**
     * Announces typing to the room's current members immediately, then re-announces every
     * configured interval until cancelled. Members are re-resolved each tick so membership
     * changes during a long composition are respected; the interval is re-read so hot config
     * reloads take effect.
     */
    private suspend fun announceTyping(roomId: RoomId) {
        while (true) {
            val interval = orchestratorConfig.value.typingIndicatorInterval
            val members = roomRepository.membersOfRoom(roomId)
            if (members.isNotEmpty()) {
                try {
                    messageCarrier.sendTypingIndicator(members, roomId, interval)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(
                        component = LogComponent.MESSAGING,
                        event = LogEvent.TYPING_INDICATOR_DISPATCH_FAILED,
                        message = "Typing indicator announcement failed",
                        fields = mapOf("roomId" to roomId, "error" to e.toString()),
                    )
                }
            }
            delay(interval)
        }
    }

    private suspend fun onTypingIndicatorReceived(event: TypingIndicatorEvent) {
        val scope = serviceScope ?: return
        val localAccountId = localIdentity.getLocalAccountId()
        if (event.senderAccountId == localAccountId) return
        // Typing from anyone without an ACTIVE row (removed, never-member, pre-fold) or without WRITE is
        // ignored — the same boundary as the render policy, for an ephemeral signal (I15). Outbound needs no
        // check on membership: announceTyping fans out via membersOfRoom, which is ACTIVE-only.
        val sender = roomRepository.memberRowOf(event.roomId, event.senderAccountId)
        if (sender?.status != RoomMemberStatus.ACTIVE || AccessBit.WRITE !in sender.accessBits) return

        val key = TypingKey(event.roomId, event.senderAccountId)
        // Idle-timeout at ~2x the announced cadence (tolerates one lost indicator).
        val timeoutMillis = event.interval * 2
        val timeoutJob = scope.launch {
            delay(timeoutMillis)
            onTypingTimedOut(key)
        }

        val previous = typingTimeoutMutex.withLock {
            _typingState.value += (event.roomId to ((_typingState.value[event.roomId]
                ?: emptySet()) + event.senderAccountId))
            typingTimeoutJobs.put(key, timeoutJob)
        }
        previous?.cancel()
    }

    private suspend fun onTypingTimedOut(key: TypingKey) {
        // Identity check: a newer indicator may have re-registered a fresh timeout job after
        // this one fired; only clear the account if our job is still the registered one.
        val self = currentCoroutineContext().job
        val cleared = typingTimeoutMutex.withLock {
            if (typingTimeoutJobs[key] !== self) return@withLock false
            typingTimeoutJobs.remove(key)
            true
        }
        if (!cleared) return
        _typingState.update { current ->
            val roomSet = current[key.roomId] ?: return@update current
            val newSet = roomSet - key.accountId
            if (newSet.isEmpty()) current - key.roomId else current + (key.roomId to newSet)
        }
    }

    override suspend fun sendMessage(
        roomId: RoomId,
        message: Message,
    ): SendMessageResult {
        val scope = serviceScope ?: error("MessagingService not started")
        val localAccountId = localIdentity.getLocalAccountId()
        val own = roomRepository.memberRowOf(roomId, localAccountId)
        if (own?.status != RoomMemberStatus.ACTIVE) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.APPEND_REFUSED,
                message = "Text message not sent — local account is not an active member of the room",
                fields = mapOf("roomId" to roomId),
            )
            return SendMessageResult.Refused(SendRefusal.NotMember)
        }
        if (AccessBit.WRITE !in own.accessBits) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.APPEND_REFUSED,
                message = "Text message not sent — local account lacks WRITE in the room",
                fields = mapOf("roomId" to roomId),
            )
            return SendMessageResult.Refused(SendRefusal.NotPermitted)
        }
        if (isControlRoom(roomId)) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.APPEND_REFUSED,
                message = "Text message not sent — a space's control room carries no content",
                fields = mapOf("roomId" to roomId),
            )
            return SendMessageResult.Refused(SendRefusal.NotPermitted)
        }

        val threadName = message.threadName?.trim()?.takeIf { it.isNotEmpty() }
        require(threadName == null || message.threadRoot != null) { "threadName needs a threadRoot" }
        if (threadName != null &&
            (threadName.length > MAX_THREAD_NAME_CHARS || threadName.encodeToByteArray().size > MAX_THREAD_NAME_BYTES)
        ) {
            return SendMessageResult.Refused(SendRefusal.TooLarge)
        }
        val links = TextLinks(message.replyTo, message.threadRoot?.let { topThreadRoot(it) }, threadName)

        val textBytes = message.content.encodeToByteArray()
        if (textBytes.size > maxTextMessageBytes) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.SIZE_EXCEEDED,
                message = "Text message exceeds maximum size",
                fields = mapOf(
                    "roomId" to roomId,
                    "size" to textBytes.size,
                    "maxTextMessageBytes" to maxTextMessageBytes,
                ),
            )
            return SendMessageResult.Refused(SendRefusal.TooLarge)
        }

        // The frame budget is text plus every attachment's encoded size; names/MIME types are
        // trimmed and the fileId width is fixed, so this needs no hashing.
        val attachmentBytes = outgoingAttachments.estimatedEncodedBytes(message.pickedFiles) + links.encodedBytes
        if (textBytes.size + attachmentBytes > maxContentBytes.value) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.SIZE_EXCEEDED,
                message = "Message with attachments exceeds the frame budget",
                fields = mapOf(
                    "roomId" to roomId,
                    "textBytes" to textBytes.size,
                    "attachmentBytes" to attachmentBytes,
                    "maxContentBytes" to maxContentBytes.value,
                ),
            )
            return SendMessageResult.Refused(SendRefusal.TooLarge)
        }

        if (message.pickedFiles.isEmpty()) {
            return when (val sent = sendText(roomId, message.content, emptyList(), links, localAccountId)) {
                is TextSend.Sent -> SendMessageResult.Sent(sent.fanout)
                is TextSend.Refused -> SendMessageResult.Refused(sent.reason)
            }
        }

        // A send with files owns a report from now until the GUI acknowledges it; hashing runs
        // in the background and the report moves to Sent or Failed.
        val sendId = Uuid.random()
        val report = OutgoingSend(
            sendId = sendId,
            roomId = roomId,
            content = message.content,
            files = message.pickedFiles.map { OutgoingFile(it.fileName, 0L, 0L, null) },
            state = OutgoingSendState.Preparing,
        )
        sends.launch(scope, report) { runFileSend(sendId, roomId, message, links, localAccountId) }
        return SendMessageResult.Preparing(sendId)
    }

    /**
     * Hashes the picked files, appends the successful ones, and drives the send's report to
     * [OutgoingSendState.Sent] or [OutgoingSendState.Failed]. Partial success still sends the
     * message; if every file is refused nothing is appended.
     */
    private suspend fun runFileSend(
        sendId: Uuid,
        roomId: RoomId,
        message: Message,
        links: TextLinks,
        localAccountId: AccountId,
    ) {
        val prepared = try {
            outgoingAttachments.prepare(message.pickedFiles) { index, hashed, total ->
                sends.updateFile(sendId, index, hashed, total)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error(
                component = LogComponent.FILE,
                event = LogEvent.FILE_TASK_FAILED,
                message = "Preparing files for a send failed",
                throwable = e,
                fields = mapOf("roomId" to roomId),
            )
            sends.update(sendId) { it.copy(state = OutgoingSendState.Failed(SendRefusal.SendFailed)) }
            return
        }
        sends.update(sendId) { report ->
            report.copy(
                files = report.files.mapIndexed { index, file ->
                    when (val result = prepared[index]) {
                        is PrepareResult.Prepared -> file.copy(
                            fileName = result.attachment.fileName,
                            hashedBytes = result.attachment.totalBytes,
                            totalBytes = result.attachment.totalBytes,
                        )

                        is PrepareResult.Refused -> file.copy(refusal = result.refusal)
                    }
                },
            )
        }
        val attachments = prepared.mapNotNull { (it as? PrepareResult.Prepared)?.attachment }
        if (attachments.isEmpty()) {
            sends.update(sendId) { it.copy(state = OutgoingSendState.Failed(null)) }
            return
        }
        // The stored descriptor owns the name/MIME type on the wire, which may differ from the
        // picked display metadata the pre-import estimate used; re-check the real encoded size.
        val encodedBytes = message.content.encodeToByteArray().size + attachments.sumOf { it.encodedSize() } +
                links.encodedBytes
        if (encodedBytes > maxContentBytes.value) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.SIZE_EXCEEDED,
                message = "Prepared message exceeds the frame budget",
                fields = mapOf(
                    "roomId" to roomId,
                    "encodedBytes" to encodedBytes,
                    "maxContentBytes" to maxContentBytes.value,
                ),
            )
            withContext(NonCancellable) { outgoingAttachments.release(attachments) }
            sends.update(sendId) { it.copy(state = OutgoingSendState.Failed(SendRefusal.TooLarge)) }
            return
        }
        val sent = try {
            sendText(roomId, message.content, attachments, links, localAccountId)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { outgoingAttachments.release(attachments) }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable) { outgoingAttachments.release(attachments) }
            AppLog.error(
                component = LogComponent.MESSAGING,
                event = LogEvent.APPEND_REFUSED,
                message = "Send with files failed at the append",
                throwable = e,
                fields = mapOf("roomId" to roomId),
            )
            sends.update(sendId) { it.copy(state = OutgoingSendState.Failed(SendRefusal.SendFailed)) }
            return
        }
        when (sent) {
            is TextSend.Sent -> {
                withContext(NonCancellable) { outgoingAttachments.confirm(attachments) }
                sends.update(sendId) { it.copy(state = OutgoingSendState.Sent(sent.messageId)) }
            }

            is TextSend.Refused -> {
                withContext(NonCancellable) { outgoingAttachments.release(attachments) }
                sends.update(sendId) { it.copy(state = OutgoingSendState.Failed(sent.reason)) }
            }
        }
    }

    override suspend fun acknowledgeSend(sendId: Uuid) = sends.acknowledge(sendId)

    /** A send's reply and thread fields, checked and normalised by [sendMessage]. */
    private data class TextLinks(val replyTo: MessageId?, val threadRoot: MessageId?, val threadName: String?) {
        val encodedBytes: Int get() = DagPayload.Text.extensionBytesFor(replyTo, threadRoot, threadName)
    }

    /** The thread to post in for [threadRoot]: a message inside a thread stands for its thread's root. */
    private suspend fun topThreadRoot(threadRoot: MessageId): MessageId =
        (messageRepository.findById(threadRoot)?.payload as? DagPayload.Text)?.threadRoot ?: threadRoot

    private sealed interface TextSend {
        data class Sent(val messageId: MessageId, val fanout: FanoutReport) : TextSend
        data class Refused(val reason: SendRefusal) : TextSend
    }

    private suspend fun sendText(
        roomId: RoomId,
        content: String,
        wireAttachments: List<DagPayload.Attachment>,
        links: TextLinks,
        localAccountId: AccountId,
    ): TextSend {
        val payload = try {
            dagEngine.append(
                roomId,
                MessageDraft.Text(content, wireAttachments, links.replyTo, links.threadRoot, links.threadName),
            )
        } catch (_: DagException.FrontierUnavailable) {
            AppLog.warn(
                component = LogComponent.MESSAGING,
                event = LogEvent.APPEND_REFUSED,
                message = "Text message not sent — room holds messages but the chainable frontier is empty",
                fields = mapOf("roomId" to roomId),
            )
            return TextSend.Refused(SendRefusal.HistoryIncomplete)
        }

        val item = checkNotNull(payload.toDisplayItem()) { "Text draft appended as non-displayable payload" }
        notifyWindowsNewItem(IngestResult.Inserted(payload), item)

        val reports = pushToMembers(roomId, payload)
        if (reports.isEmpty()) {
            return TextSend.Sent(
                payload.messageId,
                FanoutReport(membersTotal = 0, membersQueued = 0, membersPullOnly = 0),
            )
        }

        // The text is on its way first; per-device sealing must not delay it.
        outgoingAttachments.startPushes(wireAttachments.map { it.fileId }, reports.map { it.first })

        return TextSend.Sent(
            payload.messageId,
            aggregateFanout(reports.filter { it.first != localAccountId }.map { it.second }),
        )
    }

    /**
     * Pushes [payload] to every ACTIVE member of [roomId], in parallel. The local account's own other devices get
     * the push too (multi-device latency); the pull path converges them regardless. Reports are paired by member
     * so a caller can drop the self report.
     */
    private suspend fun pushToMembers(roomId: RoomId, payload: DagPayload): List<Pair<AccountId, AccountPushReport>> {
        val members = roomRepository.membersOfRoom(roomId)
        if (members.isEmpty()) {
            AppLog.debug(
                component = LogComponent.MESSAGING,
                event = LogEvent.MESSAGE_NO_PEERS,
                message = "No room members to send to",
                fields = mapOf(
                    "roomId" to roomId,
                    "messageId" to payload.messageId,
                ),
            )
            return emptyList()
        }

        val reports = coroutineScope {
            members.map { member ->
                async {
                    member to messageCarrier.sendMessage(member, payload)
                }
            }.awaitAll()
        }

        AppLog.info(
            component = LogComponent.MESSAGING,
            event = LogEvent.OUTBOX_MESSAGE_QUEUED,
            message = "Outbound message sent to room members",
            fields = mapOf(
                "roomId" to roomId,
                "messageId" to payload.messageId,
                "memberCount" to members.size,
            ),
        )
        return reports
    }

    override suspend fun react(roomId: RoomId, target: MessageId, key: String, add: Boolean): MarkResult {
        require(key.isNotBlank()) { "reaction key must not be blank" }
        markRefusal(roomId, AccessBit.REACT)?.let { return MarkResult.Refused(it) }
        if (key.encodeToByteArray().size > MAX_REACTION_KEY_BYTES) {
            return MarkResult.Refused(SendRefusal.TooLarge)
        }
        val payload = try {
            dagEngine.append(roomId, MessageDraft.Reaction(target, key, markOp(add)))
        } catch (_: DagException.FrontierUnavailable) {
            return MarkResult.Refused(historyIncomplete(roomId, "Reaction"))
        }
        refreshMarks(roomId, listOf(target))
        pushToMembers(roomId, payload)
        return MarkResult.Done
    }

    override suspend fun pin(roomId: RoomId, target: MessageId, add: Boolean): MarkResult {
        markRefusal(roomId, AccessBit.PIN)?.let { return MarkResult.Refused(it) }
        try {
            roomEvents.publishPin(roomId, target, markOp(add))
        } catch (_: DagException.FrontierUnavailable) {
            return MarkResult.Refused(historyIncomplete(roomId, "Pin"))
        }
        return MarkResult.Done
    }

    private fun markOp(add: Boolean): MarkOp = if (add) MarkOp.ADD else MarkOp.REMOVE

    /**
     * Why the local account may not mark in [roomId], or null when it may: only an ACTIVE member holding [bit]
     * can (the honest client's pre-check; the fold judges regardless).
     */
    private suspend fun markRefusal(roomId: RoomId, bit: AccessBit): SendRefusal? {
        val row = roomRepository.memberRowOf(roomId, localIdentity.getLocalAccountId())
        val refusal = when {
            row == null || row.status != RoomMemberStatus.ACTIVE -> SendRefusal.NotMember
            bit !in row.accessBits || isControlRoom(roomId) -> SendRefusal.NotPermitted

            else -> return null
        }
        AppLog.warn(
            component = LogComponent.MESSAGING,
            event = LogEvent.APPEND_REFUSED,
            message = "Mark not appended — local account may not do this in the room",
            fields = mapOf("roomId" to roomId, "refusal" to refusal),
        )
        return refusal
    }

    private fun historyIncomplete(roomId: RoomId, what: String): SendRefusal {
        AppLog.warn(
            component = LogComponent.MESSAGING,
            event = LogEvent.APPEND_REFUSED,
            message = "$what not sent — room holds messages but the chainable frontier is empty",
            fields = mapOf("roomId" to roomId),
        )
        return SendRefusal.HistoryIncomplete
    }

    override suspend fun pinned(roomId: RoomId): List<MessageDisplayItem> =
        markedItems(messageRepository.pinnedMessages(roomId).mapNotNull { it.payload.toDisplayItem() }, roomId)

    /** [messageId]'s payload unless it is unknown here or hidden by the room's render policy. */
    private suspend fun visiblePayload(messageId: MessageId): DagPayload? {
        val payload = messageRepository.findById(messageId)?.payload ?: return null
        return payload.takeIf { messageRepository.isRenderable(it.roomId, messageId) }
    }

    /** [items] with their marks, read with one query for the whole list. */
    private suspend fun markedItems(items: List<MessageDisplayItem>, roomId: RoomId): List<MessageDisplayItem> {
        val texts = items.filterIsInstance<MessageDisplayItem.Text>().map { it.messageId }
        if (texts.isEmpty()) return items
        val marksByTarget = messageRepository.marksOf(roomId, texts).groupBy { it.target }
        val localAccountId = localIdentity.getLocalAccountId()
        return items.map { item ->
            if (item is MessageDisplayItem.Text) {
                markedText(item, marksByTarget[item.messageId].orEmpty(), localAccountId)
            } else {
                item
            }
        }
    }

    /** [text] with the reactions and pin among [marksOnThis] (the marks on this message only, in `marksOf` order). */
    private fun markedText(
        text: MessageDisplayItem.Text,
        marksOnThis: List<MessageMark>,
        localAccountId: AccountId,
    ): MessageDisplayItem.Text {
        val reactions = marksOnThis
            .filter { it.type == DagPayloadType.REACTION }
            .groupBy { it.key }
            .map { (key, group) ->
                val accounts = group.map { it.author }
                ReactionSummary(key, accounts, includesMe = localAccountId in accounts)
            }
        return text.copy(reactions = reactions, pinned = marksOnThis.any { it.type == DagPayloadType.PIN })
    }

    /** Re-reads the marks on [targets] (every loaded message when null) in each open window of [roomId]. */
    private suspend fun refreshMarks(roomId: RoomId, targets: Collection<MessageId>?) {
        val windows = windowsMapMutex.withLock { openWindows.filterKeys { it.roomId == roomId }.values.toList() }
        windows.forEach { it.refreshMarks(targets) }
    }

    /** A reaction or pin node changed its verification state: its target's marks may have changed with it. */
    private suspend fun refreshMarksOfVerified(change: VerificationStateChange) {
        val hasWindows = windowsMapMutex.withLock { openWindows.keys.any { it.roomId == change.roomId } }
        if (!hasWindows) return
        val target = messageRepository.findById(change.messageId)?.payload?.markTarget ?: return
        refreshMarks(change.roomId, listOf(target))
    }

    override suspend fun getMessage(messageId: MessageId): MessageDisplayItem? {
        // Replies and thread roots point at any id, so the render policy applies here too.
        val payload = visiblePayload(messageId) ?: return null
        val item = payload.toDisplayItem() ?: return null
        return markedItems(listOf(item), payload.roomId).single()
    }

    override suspend fun search(
        query: String,
        roomId: RoomId?,
        after: SearchCursor?,
        limit: Int,
    ): MessageSearchPage {
        require(limit in 1..MessageSearchQuery.MAX_LIMIT) { "limit must be in 1..${MessageSearchQuery.MAX_LIMIT}" }
        val rows = messageRepository.searchRenderable(
            query = query,
            roomId = roomId,
            cursor = after?.let { MessageCursor(it.createdAt, it.messageId) },
            limit = limit,
        )
        val hits = rows.mapNotNull { stored ->
            val item = stored.payload.toDisplayItem() as? MessageDisplayItem.Text ?: return@mapNotNull null
            MessageSearchHit(stored.payload.roomId, item)
        }
        // A full page may have more behind it; the cursor sits on the last row SQL returned, hit or not.
        val next = rows.takeIf { it.size == limit }?.last()?.payload?.let { SearchCursor(it.createdAt, it.messageId) }
        return MessageSearchPage(hits, next, SearchTerms.of(query))
    }

    override suspend fun openRoom(roomId: RoomId, initialPageSize: Int, anchor: MessageId?): RoomMessageWindow =
        openWindow(WindowKey(roomId, threadRoot = null), initialPageSize, anchor)

    override suspend fun openThread(
        roomId: RoomId,
        threadRoot: MessageId,
        initialPageSize: Int,
        anchor: MessageId?,
    ): RoomMessageWindow = openWindow(WindowKey(roomId, threadRoot), initialPageSize, anchor)

    override suspend fun threads(roomId: RoomId): List<ThreadSummary> = messageRepository.threadSummaries(roomId)

    private suspend fun openWindow(key: WindowKey, initialPageSize: Int, anchor: MessageId?): RoomMessageWindow {
        windowsMapMutex.withLock {
            check(openWindows[key] == null) {
                "Room ${key.roomId} (thread ${key.threadRoot}) is already open; close it first"
            }
            val window =
                DefaultRoomMessageWindow(
                    key,
                    initialPageSize,
                    anchor,
                    serviceScope ?: error("MessagingService not started"),
                )
            openWindows[key] = window
            return window
        }
    }

    private suspend fun notifyWindowsNewItem(result: IngestResult, item: MessageDisplayItem) {
        val payload = result.payload
        val threadRoot = (payload as? DagPayload.Text)?.threadRoot
        val (window, mainWindow) = windowsMapMutex.withLock {
            openWindows[WindowKey(payload.roomId, threadRoot)] to openWindows[WindowKey(payload.roomId, null)]
        }
        // A message in a thread changes its root's summary in the main chat.
        if (threadRoot != null) mainWindow?.refreshThread(threadRoot)
        if (window == null) return
        val orphanGap: MessageDisplayItem.Gap? = (result as? IngestResult.BecameOrphan)?.let {
            MessageDisplayItem.Gap(
                messageId = payload.messageId,
                accountId = payload.senderAccountId,
                timestamp = payload.createdAt,
                missingPrevIds = it.missingPrevIds,
            )
        }
        // A reaction may have arrived before its target.
        val marked = markedItems(listOf(item), payload.roomId).single()
        window.onNewItem(marked, result.closedGapMissingPrevIds, orphanGap)
    }

    /**
     * A stored message became REJECTED — drop it from any open window so a previously displayed
     * (e.g. PENDING) message is removed from the GUI.
     */
    private suspend fun notifyWindowsRejected(change: VerificationStateChange) {
        val windows = windowsMapMutex.withLock { openWindows.filterKeys { it.roomId == change.roomId }.values.toList() }
        if (windows.isEmpty()) return
        windows.forEach { it.onItemRejected(change.messageId) }
        val payload = messageRepository.findById(change.messageId)?.payload
        if (payload is DagPayload.Call) refreshCallLog(change.roomId)
        val threadRoot = (payload as? DagPayload.Text)?.threadRoot
        if (threadRoot != null) windows.forEach { it.refreshThread(threadRoot) }
    }

    /**
     * Renderability was already decided by the caller via the renderable check
     * in the ingest collector; only the notification policy applies here: no self-notify.
     * The emitted item is policy-vetted and unformatted.
     */
    private suspend fun emitIncomingEventIfNeeded(payload: DagPayload, item: MessageDisplayItem) {
        val localAccountId = localIdentity.getLocalAccountId()
        if (payload.senderAccountId == localAccountId) return
        incomingMessageEventFlow.emit(
            IncomingMessageEvent(
                roomId = payload.roomId,
                senderAccountId = payload.senderAccountId,
                item = item,
            )
        )
    }

    override suspend fun roomPreview(roomId: RoomId, scanLimit: Int): RoomPreview? {
        // Renderable-first page (docs/room events.md §3): the query skips
        // REJECTED-verdict and hidden-author rows alike, so the first displayable
        // row is the latest visible message. A re-fold converges the result on
        // re-pull — no re-evaluation is needed here.
        for (row in messageRepository.renderableMessagesInRoom(roomId, scanLimit)) {
            val msg = row.payload
            val item = msg.toDisplayItem() ?: continue
            return RoomPreview(
                messageId = msg.messageId,
                senderAccountId = msg.senderAccountId,
                timestamp = msg.createdAt,
                item = item,
            )
        }
        return null
    }

    /**
     * Collapses per-member push reports into the send-time reachability snapshot.
     * A member counts as queued with at least one device in the outbox now;
     * everything else is pull-only (deferred, no devices, failed pushes).
     */
    private fun aggregateFanout(reports: List<AccountPushReport>): FanoutReport {
        val queued = reports.count { it.devicesQueued > 0 }
        return FanoutReport(
            membersTotal = reports.size,
            membersQueued = queued,
            membersPullOnly = reports.size - queued,
        )
    }

    /**
     * Single displayability decision point: maps a payload to its GUI display
     * item, or null when the payload is not chat-transcript content
     * (control-plane events). Exhaustive on purpose — a new payload type must
     * be handled here explicitly.
     */
    private fun DagPayload.toDisplayItem(): MessageDisplayItem? =
        when (this) {
        is DagPayload.Text -> MessageDisplayItem.Text(
            messageId = messageId,
            accountId = senderAccountId,
            timestamp = createdAt,
            text = text,
            attachments = attachments.map {
                MessageAttachment(
                    fileId = it.fileId,
                    fileName = it.fileName,
                    mimeType = it.mimeType,
                    totalBytes = it.totalBytes,
                    mediaSize = it.pixelSize?.let { size -> MediaSize(size.width, size.height) },
                )
            },
            replyTo = replyTo,
            threadRoot = threadRoot,
            threadName = threadName,
        )

            // Only an unreadable TEXT is a placeholder in the transcript; any other opaque node is not content.
            is DagPayload.Opaque -> if (payloadType == DagPayloadType.TEXT) {
                MessageDisplayItem.Unreadable(
                    messageId = messageId,
                    accountId = senderAccountId,
                    timestamp = createdAt,
                )
            } else {
                null
            }

            // A call node is not a message: only a main chat shows it, through [toCallItem].
            is DagPayload.Call -> null

            // Marks are never transcript items; they are folded into their target's item later.
            is DagPayload.Reaction, is DagPayload.Pin -> null

        is DagPayload.GlobalEvent,
        is DagPayload.RoomEvent -> null
        }

    private fun DagPayload.Call.toCallItem() = MessageDisplayItem.Call(
        messageId = messageId,
        accountId = senderAccountId,
        timestamp = createdAt,
        device = authorDeviceId,
        change = change,
        boundary = boundary,
    )

    /** Re-reads [roomId]'s call log into its open main chat: call lines are not threaded. */
    private suspend fun refreshCallLog(roomId: RoomId) {
        val window = windowsMapMutex.withLock { openWindows[WindowKey(roomId, null)] } ?: return
        window.refreshCalls()
    }

    private inner class DefaultRoomMessageWindow(
        private val key: WindowKey,
        initialPageSize: Int,
        initialAnchor: MessageId?,
        scope: CoroutineScope,
    ) : RoomMessageWindow {
        private val roomId: RoomId = key.roomId

        private val _displayItems = MutableStateFlow<List<MessageDisplayItem>>(emptyList())
        override val displayItems: StateFlow<List<MessageDisplayItem>> = _displayItems.asStateFlow()

        private val _hasMoreOlder = MutableStateFlow(false)
        override val hasMoreOlder: StateFlow<Boolean> = _hasMoreOlder.asStateFlow()

        private val _hasMoreNewer = MutableStateFlow(false)
        override val hasMoreNewer: StateFlow<Boolean> = _hasMoreNewer.asStateFlow()

        private val _calls = MutableStateFlow<List<MessageDisplayItem.Call>>(emptyList())
        override val calls: StateFlow<List<MessageDisplayItem.Call>> = _calls.asStateFlow()

        @Volatile
        private var closed = false

        /**
         * Cursors of the oldest and newest currently-loaded rows; the next older page is loaded strictly
         * below [oldestCursor], the next newer one strictly above [newestCursor]. Guarded by [windowMutex].
         */
        private var oldestCursor: MessageCursor? = null
        private var newestCursor: MessageCursor? = null

        /**
         * Bumped by every reload. A load reads it before its query and applies its page only if it is
         * unchanged, so a reload always wins over a page that was in flight. Guarded by [windowMutex].
         */
        private var generation = 0

        /**
         * Bumped by every live change ([onNewItem], [onItemRejected]). A load that ends at the present reads
         * again when it changed during its query: the change was applied to (or skipped past) the list the
         * load is about to replace. Guarded by [windowMutex].
         */
        private var liveChanges = 0

        /**
         * Serializes read-modify-write of [_displayItems] / the cursors between [loadOlder], [loadNewer],
         * [jumpTo] (caller coroutines) and [onNewItem] (pipeline collector coroutine). Held only to plan and
         * apply a load, never across its queries.
         */
        private val windowMutex = Mutex()

        /** Serializes [refreshMarks] read-to-apply, so an older marks read never lands over a newer one. */
        private val marksMutex = Mutex()

        init {
            // Load asynchronously; displayItems starts empty and populates once loaded.
            scope.launch {
                if (!reload(initialAnchor, initialPageSize)) reload(anchor = null, initialPageSize)
                refreshCalls()
            }
        }

        /**
         * Replaces the window's content with the page around [anchor], or the latest page when it is null.
         * False, with the window untouched, when [anchor] is not a message of this window.
         */
        private suspend fun reload(anchor: MessageId?, pageSize: Int): Boolean {
            val anchorPayload = anchor?.let { anchorPayloadOrNull(it) ?: return false }
            val half = maxOf(pageSize / 2, 1)
            do {
                val (gen, changes) = windowMutex.withLock { ++generation to liveChanges }
                val older: List<DagPayload>
                val newer: List<DagPayload>
                val hasMoreOlder: Boolean
                val hasMoreNewer: Boolean
                if (anchorPayload == null) {
                    older = loadOlderPage(pageSize, cursor = null)
                    newer = emptyList()
                    hasMoreOlder = older.size >= pageSize
                    hasMoreNewer = false
                } else {
                    older = loadOlderPage(half, anchorPayload.cursor())
                    newer = loadNewerPage(half, anchorPayload.cursor())
                    hasMoreOlder = older.size >= half
                    hasMoreNewer = newer.size >= half
                }
                // Display order: oldest -> newest.
                val payloads = older.asReversed() + listOfNotNull(anchorPayload) + newer
                val items = buildItems(payloads)
                val stale = windowMutex.withLock {
                    if (gen != generation) return true
                    if (!hasMoreNewer && liveChanges != changes) return@withLock true
                    oldestCursor = payloads.firstOrNull()?.cursor()
                    newestCursor = payloads.lastOrNull()?.cursor()
                    _hasMoreOlder.value = hasMoreOlder
                    _hasMoreNewer.value = hasMoreNewer
                    _displayItems.value = items
                    false
                }
            } while (stale)
            return true
        }

        /** The anchor's payload when it is a displayed, renderable message of exactly this window, else null. */
        private suspend fun anchorPayloadOrNull(anchor: MessageId): DagPayload? {
            val payload = messageRepository.findById(anchor)?.payload ?: return null
            val inWindow = payload.roomId == roomId && (payload as? DagPayload.Text)?.threadRoot == key.threadRoot
            val shown = payload.toDisplayItem() != null && messageRepository.isRenderable(roomId, anchor)
            return payload.takeIf { inWindow && shown }
        }

        override suspend fun jumpTo(anchor: MessageId?, pageSize: Int): Boolean = !closed && reload(anchor, pageSize)

        override suspend fun loadOlder(pageSize: Int): Int {
            if (closed) return 0
            val (gen, cursor) = windowMutex.withLock { generation to oldestCursor }
            if (cursor == null) return 0

            val page = loadOlderPage(pageSize, cursor)
            val items = buildItems(page.asReversed())
            return windowMutex.withLock {
                if (gen != generation) return@withLock 0
                page.lastOrNull()?.let { oldestCursor = it.cursor() }
                _hasMoreOlder.value = page.size >= pageSize
                _displayItems.value = items + _displayItems.value
                page.size
            }
        }

        override suspend fun loadNewer(pageSize: Int): Int {
            var loaded = 0
            do {
                if (closed) return loaded
                val (gen, cursor, changes) = windowMutex.withLock { Triple(generation, newestCursor, liveChanges) }
                if (cursor == null || !_hasMoreNewer.value) return loaded

                val page = loadNewerPage(pageSize, cursor)
                val items = buildItems(page)
                val again = windowMutex.withLock {
                    if (gen != generation) return loaded
                    page.lastOrNull()?.let { newestCursor = it.cursor() }
                    _displayItems.value += items
                    loaded += page.size
                    val atPresent = page.size < pageSize
                    // A message that arrived during the query was skipped as past the loaded range: read on.
                    val missed = atPresent && liveChanges != changes
                    _hasMoreNewer.value = !atPresent || missed
                    missed
                }
            } while (again)
            return loaded
        }

        /**
         * The page strictly below [cursor] (or the latest page), newest first. The page is renderable-first
         * (docs/room events.md §3): hidden rows never leave the DB, so the cursor always sits on a rendered row.
         */
        private suspend fun loadOlderPage(limit: Int, cursor: MessageCursor?): List<DagPayload> {
            val rows = if (key.threadRoot == null) {
                messageRepository.renderableMessagesInRoom(roomId, limit, cursor)
            } else {
                messageRepository.renderableThreadMessages(roomId, key.threadRoot, limit, cursor)
            }
            return rows.map { it.payload }
        }

        /** The page strictly above [cursor], oldest first. */
        private suspend fun loadNewerPage(limit: Int, cursor: MessageCursor): List<DagPayload> {
            val rows = if (key.threadRoot == null) {
                messageRepository.renderableMessagesInRoomAfter(roomId, limit, cursor)
            } else {
                messageRepository.renderableThreadMessagesAfter(roomId, key.threadRoot, limit, cursor)
            }
            return rows.map { it.payload }
        }

        private fun DagPayload.cursor() = MessageCursor(createdAt = createdAt, messageId = messageId)

        /** Display items (oldest -> newest) for [payloads], with their orphan gaps and thread summaries. */
        private suspend fun buildItems(payloads: List<DagPayload>): List<MessageDisplayItem> {
            if (payloads.isEmpty()) return emptyList()
            val gapsByOrphanId = causalHoldRepository.findByRoom(roomId)
                .groupBy(keySelector = { it.orphanedMessageId }, valueTransform = { it.missingPrevId })
            return markedItems(buildDisplayList(payloads, gapsByOrphanId, threadSummaries()), roomId)
        }

        /**
         * Re-reads the room's call log into [calls], and places its nodes within the loaded range among the
         * items; past it they come with [loadNewer].
         */
        suspend fun refreshCalls() {
            if (closed || key.threadRoot != null) return
            val log = messageRepository.renderableCallNodes(roomId).map { it.toCallItem() }
            windowMutex.withLock {
                liveChanges++
                _calls.value = log
                val lower = oldestCursor
                val upper = if (_hasMoreNewer.value) newestCursor else null
                val lines = log.filter { line ->
                    (lower == null || !line.isDisplayBefore(lower)) && (upper == null || !line.isDisplayAfter(upper))
                }
                // Stable sort: an orphan's gap shares its message's key and stays right before it.
                _displayItems.value = (_displayItems.value.filterNot { it is MessageDisplayItem.Call } + lines)
                    .sortedWith { x, y -> if (x.isDisplayAfter(y)) 1 else if (y.isDisplayAfter(x)) -1 else 0 }
            }
        }

        /** The main chat's thread summaries by root, read for each page it builds. */
        private suspend fun threadSummaries(): Map<MessageId, ThreadSummary> =
            if (key.threadRoot != null) emptyMap() else messageRepository.threadSummaries(roomId)
                .associateBy { it.rootId }

        /** Re-reads [threadRoot]'s summary onto its root message, when this main chat shows it. */
        suspend fun refreshThread(threadRoot: MessageId) {
            if (closed || key.threadRoot != null) return
            val summary = messageRepository.threadSummaries(roomId, threadRoot).firstOrNull()
            windowMutex.withLock {
                _displayItems.value = _displayItems.value.map { item ->
                    if (item is MessageDisplayItem.Text && item.messageId == threadRoot) item.copy(thread = summary) else item
                }
            }
        }

        /** Re-reads the marks of the loaded messages in [targets] (all of them when null) onto their items. */
        suspend fun refreshMarks(targets: Collection<MessageId>?) = marksMutex.withLock {
            if (closed) return@withLock
            val ids = _displayItems.value.filterIsInstance<MessageDisplayItem.Text>()
                .map { it.messageId }
                .filter { targets == null || it in targets }
                .toSet()
            if (ids.isEmpty()) return@withLock
            val marksByTarget = messageRepository.marksOf(roomId, ids).groupBy { it.target }
            val localAccountId = localIdentity.getLocalAccountId()
            windowMutex.withLock {
                liveChanges++
                _displayItems.value = _displayItems.value.map { item ->
                    if (item is MessageDisplayItem.Text && item.messageId in ids) {
                        markedText(item, marksByTarget[item.messageId].orEmpty(), localAccountId)
                    } else {
                        item
                    }
                }
            }
        }

        override suspend fun close() {
            if (closed) return
            closed = true
            windowsMapMutex.withLock {
                if (openWindows[key] === this) {
                    openWindows.remove(key)
                }
            }
        }

        suspend fun onNewItem(
            item: MessageDisplayItem,
            closedGapMissingPrevIds: List<MessageId>,
            orphanGap: MessageDisplayItem.Gap?,
        ) {
            if (closed) return
            windowMutex.withLock {
                liveChanges++
                val current = _displayItems.value.toMutableList()
                // Past the loaded range the message is read by loadNewer, not inserted here.
                val beyondLoaded = _hasMoreNewer.value && current.lastOrNull()?.let { item.isDisplayAfter(it) } == true

                if (closedGapMissingPrevIds.isNotEmpty()) {
                    val closedSet = closedGapMissingPrevIds.toSet()
                    for (i in current.indices) {
                        val item = current[i]
                        if (item is MessageDisplayItem.Gap) {
                            val remaining = item.missingPrevIds.filter { it !in closedSet }
                            if (remaining.size != item.missingPrevIds.size) {
                                current[i] = item.copy(missingPrevIds = remaining)
                            }
                        }
                    }
                    current.removeAll {
                        it is MessageDisplayItem.Gap && it.missingPrevIds.isEmpty()
                    }
                }

                // Display list is oldest -> newest; insert before the first item newer than [item].
                // Composite order (timestamp, messageId) matches the DB display-order index.
                // messageId is the primary key, so the pair is unique among display items.
                // An orphan's gap goes right before it: what's missing is its predecessor.
                val insertIdx = current.indexOfFirst { it.isDisplayAfter(item) }
                val toInsert = listOfNotNull(orphanGap, item)
                when {
                    beyondLoaded -> Unit
                    insertIdx == -1 -> current.addAll(toInsert)
                    else -> current.addAll(insertIdx, toInsert)
                }

                _displayItems.value = current
            }
        }

        /** Remove a displayed item whose message became REJECTED. The orphan gap shares the message id, so it is removed as well. */
        suspend fun onItemRejected(messageId: MessageId) {
            if (closed) return
            windowMutex.withLock {
                liveChanges++
                _displayItems.value = _displayItems.value.filterNot { it.messageId == messageId }
            }
        }

        /** Whether `this` sorts strictly before / after [cursor] in the composite display order. */
        private fun MessageDisplayItem.isDisplayBefore(cursor: MessageCursor): Boolean =
            if (timestamp != cursor.createdAt) timestamp < cursor.createdAt else messageId < cursor.messageId

        private fun MessageDisplayItem.isDisplayAfter(cursor: MessageCursor): Boolean =
            if (timestamp != cursor.createdAt) timestamp > cursor.createdAt else messageId > cursor.messageId

        private fun MessageDisplayItem.withThread(summary: ThreadSummary?): MessageDisplayItem =
            if (summary != null && this is MessageDisplayItem.Text) copy(thread = summary) else this

        /**
         * True if `this` is strictly newer than [other] per the composite display order
         * `(createdAt, messageId)`.
         */
        private fun MessageDisplayItem.isDisplayAfter(other: MessageDisplayItem): Boolean {
            if (timestamp != other.timestamp) return timestamp > other.timestamp
            return messageId > other.messageId
        }

        private fun buildDisplayList(
            messages: List<DagPayload>,
            gapsByOrphanId: Map<MessageId, List<MessageId>>,
            summaries: Map<MessageId, ThreadSummary>,
        ): List<MessageDisplayItem> {
            val items = mutableListOf<MessageDisplayItem>()
            for (msg in messages) {
                val item = if (msg is DagPayload.Call) {
                    msg.toCallItem()
                } else {
                    msg.toDisplayItem()?.withThread(summaries[msg.messageId]) ?: continue
                }
                // An orphan's gap goes right before it: what's missing is its predecessor.
                val orphanedGap = gapsByOrphanId[msg.messageId]
                if (orphanedGap != null) {
                    items.add(
                        MessageDisplayItem.Gap(
                            messageId = msg.messageId,
                            accountId = msg.senderAccountId,
                            timestamp = msg.createdAt,
                            missingPrevIds = orphanedGap,
                        )
                    )
                }
                items.add(item)
            }
            return items
        }
    }
}
