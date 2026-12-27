package org.yapyap.gui.state

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDelivery
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageSearchPage
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.message.RoomUnread
import org.yapyap.orchestrator.runtime.message.SearchCursor
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.orchestrator.runtime.message.UnreadMessages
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
    override val unread = MutableStateFlow<Map<RoomId, RoomUnread>?>(emptyMap())
    override val missingNewest = MutableStateFlow<Set<RoomId>>(emptySet())
    private val unreadItems = mutableMapOf<RoomId, List<MessageDisplayItem>>()

    /** Adds [item] to the unread messages of [roomId]. */
    fun arrive(roomId: RoomId, item: MessageDisplayItem) = setUnread(roomId, unreadItems[roomId].orEmpty() + item)

    override suspend fun markRead(roomId: RoomId) = setUnread(roomId, emptyList())

    private fun setUnread(roomId: RoomId, items: List<MessageDisplayItem>) {
        unreadItems[roomId] = items
        unread.update {
            if (items.isEmpty()) it.orEmpty() - roomId
            else it.orEmpty() + (roomId to RoomUnread(items.size, items.first().messageId, items.last().messageId))
        }
    }

    override suspend fun unreadMessages(roomId: RoomId, beyond: ReadPosition): UnreadMessages {
        val items = unreadItems[roomId].orEmpty()
        return UnreadMessages(
            items.filter { it.messageId !in beyond.tips },
            ReadPosition(items.map { it.messageId }.toSet(), emptySet(), emptySet()),
        )
    }

    val pinChanges = MutableSharedFlow<RoomId>(extraBufferCapacity = 16)
    override val pinsChanged: Flow<RoomId> = pinChanges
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

    /** How many times [getMessage] was called. */
    var messageReads = 0

    /** One call of [react] or [pin]; a pin has no [key]. */
    data class MarkCall(val target: MessageId, val key: String?, val add: Boolean)

    /** Every [react] and [pin] call, in order. */
    val markCalls = mutableListOf<MarkCall>()

    /** What [react] and [pin] answer. */
    var markResult: Outcome<SendRefusal> = Outcome.Published

    /** What [pinned] lists; [pinnedReads] counts its calls. */
    var pinnedItems: List<MessageDisplayItem> = emptyList()
    var pinnedReads = 0

    override suspend fun react(roomId: RoomId, target: MessageId, key: String, add: Boolean): Outcome<SendRefusal> {
        markCalls += MarkCall(target, key, add)
        return markResult
    }

    override suspend fun pin(roomId: RoomId, target: MessageId, add: Boolean): Outcome<SendRefusal> {
        markCalls += MarkCall(target, null, add)
        return markResult
    }

    override suspend fun pinned(roomId: RoomId): List<MessageDisplayItem> {
        pinnedReads++
        return pinnedItems
    }

    override suspend fun getMessage(messageId: MessageId): MessageDisplayItem? {
        messageReads++
        return messages[messageId]
    }

    /** The anchor of each [openRoom] call. */
    val openedAnchors = mutableListOf<MessageId?>()

    override suspend fun openRoom(roomId: RoomId, initialPageSize: Int, anchor: MessageId?): RoomMessageWindow {
        openedAnchors += anchor
        return window
    }

    /** The window [openThread] hands out and the threads [threads] lists. */
    val threadWindow = FakeWindow()
    var threadList: List<ThreadSummary> = emptyList()
    val openedThreads = mutableListOf<MessageId>()

    /** The anchor of each [openThread] call, in the order of [openedThreads]. */
    val threadAnchors = mutableListOf<MessageId?>()

    override suspend fun openThread(
        roomId: RoomId,
        threadRoot: MessageId,
        initialPageSize: Int,
        anchor: MessageId?,
    ): RoomMessageWindow {
        openedThreads += threadRoot
        threadAnchors += anchor
        return threadWindow
    }

    override suspend fun threads(roomId: RoomId): List<ThreadSummary> = threadList

    /** What one [search] call asked for. */
    data class SearchCall(val query: String, val roomId: RoomId?, val after: SearchCursor?)

    val searchCalls = mutableListOf<SearchCall>()

    /** Answers each [search] call; by default a page without hits. */
    var searchPage: suspend (SearchCall) -> MessageSearchPage = { MessageSearchPage(emptyList(), null, SearchTerms.of(it.query)) }

    override suspend fun search(query: String, roomId: RoomId?, after: SearchCursor?, limit: Int): MessageSearchPage {
        val call = SearchCall(query, roomId, after)
        searchCalls += call
        return searchPage(call)
    }

    override suspend fun roomPreview(roomId: RoomId, scanLimit: Int): RoomPreview? = null

    override suspend fun setTyping(roomId: RoomId, isTyping: Boolean) = Unit

    class FakeWindow : RoomMessageWindow {
        val items = MutableStateFlow<List<MessageDisplayItem>>(emptyList())
        override val displayItems: StateFlow<List<MessageDisplayItem>> = items
        override val calls: StateFlow<List<MessageDisplayItem.Call>> = MutableStateFlow(emptyList())
        override val hasMoreOlder: StateFlow<Boolean> = MutableStateFlow(false)
        val moreNewer = MutableStateFlow(false)
        override val hasMoreNewer: StateFlow<Boolean> = moreNewer

        override suspend fun loadOlder(pageSize: Int): Int = 0

        var newerLoads = 0

        override suspend fun loadNewer(pageSize: Int): Int {
            newerLoads++
            return 0
        }

        /** The anchor of each [jumpTo] call; null is a jump back to the present. */
        val jumps = mutableListOf<MessageId?>()

        /** What [jumpTo] answers: false is a message that is not visible in this window. */
        var jumpResult = true

        override suspend fun jumpTo(anchor: MessageId?, pageSize: Int): Boolean {
            jumps += anchor
            return jumpResult
        }

        var closed = 0

        override suspend fun close() {
            closed++
        }
    }
}
