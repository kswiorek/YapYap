package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.protocol.MessageId

/**
 * The messages that replies quote and that a view does not hold itself: the chat, the thread panel and
 * the search results share one cache, each asking for the ids its own messages quote.
 */
class QuoteCache(private val scope: CoroutineScope, private val messaging: MessagingService) {
    private val _fetched = MutableStateFlow<Map<MessageId, MessageDisplayItem.Text?>>(emptyMap())

    /** The quoted messages read so far; a null value is a message that is unknown here or hidden. An id that is not a key is still being read. */
    val fetched: StateFlow<Map<MessageId, MessageDisplayItem.Text?>> = _fetched.asStateFlow()
    private val requested = mutableSetOf<MessageId>()

    /** Reads the message [id] once; the result lands in [fetched]. */
    fun request(id: MessageId) {
        if (!requested.add(id)) return
        scope.launch {
            val found = runGuarded { messaging.getMessage(id) }.getOrNull() as? MessageDisplayItem.Text
            _fetched.update { it + (id to found) }
        }
    }
}
