package org.yapyap.gui.state

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDelivery
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

/** Serves one [window], answers every send with [sendResult], and records sends and acknowledgements. */
class FakeMessagingService : MessagingService {
    val window = FakeWindow()
    val sent = mutableListOf<Message>()
    val acknowledged = mutableListOf<Uuid>()
    var sendResult: () -> SendMessageResult = { error("no send result set") }

    private val sends = MutableStateFlow<Map<Uuid, OutgoingSend>>(emptyMap())
    override val outgoingSends: StateFlow<Map<Uuid, OutgoingSend>> = sends

    fun report(send: OutgoingSend) {
        sends.value = sends.value + (send.sendId to send)
    }

    override val maxTextMessageBytes = 1000
    override val maxThreadNameChars = 100
    val incoming = MutableSharedFlow<IncomingMessageEvent>(extraBufferCapacity = 16)
    override val incomingMessageEvents: Flow<IncomingMessageEvent> = incoming
    override val typingState: StateFlow<Map<RoomId, Set<AccountId>>> = MutableStateFlow(emptyMap())
    override val deliveryUpdates: Flow<MessageDelivery> = emptyFlow()

    override suspend fun deliveredTo(messageId: MessageId): Set<AccountId> = emptySet()

    override suspend fun sendMessage(roomId: RoomId, message: Message): SendMessageResult {
        sent += message
        return sendResult()
    }

    override suspend fun acknowledgeSend(sendId: Uuid) {
        acknowledged += sendId
        sends.value = sends.value - sendId
    }

    /** Serves [getMessage]; unknown ids are not available. */
    val messages = mutableMapOf<MessageId, MessageDisplayItem>()

    override suspend fun getMessage(messageId: MessageId): MessageDisplayItem? = messages[messageId]

    override suspend fun openRoom(roomId: RoomId, initialPageSize: Int): RoomMessageWindow = window

    /** The window [openThread] hands out and the threads [threads] lists. */
    val threadWindow = FakeWindow()
    var threadList: List<ThreadSummary> = emptyList()
    val openedThreads = mutableListOf<MessageId>()

    override suspend fun openThread(roomId: RoomId, threadRoot: MessageId, initialPageSize: Int): RoomMessageWindow {
        openedThreads += threadRoot
        return threadWindow
    }

    override suspend fun threads(roomId: RoomId): List<ThreadSummary> = threadList

    /** Search results the GUI test wants [search] to return, whatever the query. */
    var searchHits: List<MessageSearchHit> = emptyList()

    override suspend fun search(query: String, roomId: RoomId?, limit: Int): List<MessageSearchHit> = searchHits

    override suspend fun roomPreview(roomId: RoomId, scanLimit: Int): RoomPreview? = null

    override suspend fun setTyping(roomId: RoomId, isTyping: Boolean) = Unit

    class FakeWindow : RoomMessageWindow {
        val items = MutableStateFlow<List<MessageDisplayItem>>(emptyList())
        override val displayItems: StateFlow<List<MessageDisplayItem>> = items
        override val hasMoreOlder: StateFlow<Boolean> = MutableStateFlow(false)

        override suspend fun loadOlder(pageSize: Int): Int = 0

        var closed = 0

        override suspend fun close() {
            closed++
        }
    }
}
