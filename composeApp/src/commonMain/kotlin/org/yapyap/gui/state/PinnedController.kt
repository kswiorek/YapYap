package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.pinned_load_failed

/**
 * Controller of one room's pinned-messages panel: the list is read when the panel opens ([refresh]) and, between
 * [start] and [dispose], again whenever the core reports the room's pins changed. A failed read goes to [onError].
 */
class PinnedController(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val roomId: RoomId,
    private val onError: (String) -> Unit,
) {
    private val _items = MutableStateFlow<List<MessageDisplayItem>>(emptyList())
    val items: StateFlow<List<MessageDisplayItem>> = _items.asStateFlow()
    private var pinsJob: Job? = null

    fun start() {
        pinsJob = scope.launch {
            messaging.pinsChanged.collect { if (it == roomId) refresh() }
        }
    }

    fun dispose() {
        pinsJob?.cancel()
        pinsJob = null
    }

    fun refresh() {
        scope.launch {
            val pinned = runGuarded { messaging.pinned(roomId) }.getOrElse {
                onError(getString(Res.string.pinned_load_failed))
                return@launch
            }
            _items.value = pinned
        }
    }
}
