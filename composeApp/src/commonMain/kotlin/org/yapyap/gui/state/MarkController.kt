package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.marks_publish_failed
import kotlin.time.Duration.Companion.seconds

/** How long a change waits for a second thought before it is published. */
private val MARK_WINDOW = 3.seconds

/** What a mark is about: one reaction key on a message, or the message's pin. */
sealed interface MarkKey {
    val target: MessageId

    data class Reaction(override val target: MessageId, val key: String) : MarkKey
    data class Pin(override val target: MessageId) : MarkKey
}

/**
 * One mark the user changed: [baseline] is what the core shows (or has been sent), [desired] what the
 * user wants it to be. Rows draw [desired] at once; only a difference is ever published.
 */
data class Mark(val baseline: Boolean, val desired: Boolean, internal val timer: Job)

/**
 * Debounces the reactions and pins of one room (spaces.md B3/I6): a change waits [MARK_WINDOW], and only
 * the net difference to what the core shows is published, so an add taken back inside the window sends
 * nothing. A mark stays in [marks] for one more window after it is published, until the core's own state
 * has caught up. Refusals and failures go to [onError].
 *
 * Give it a scope that outlives the screen: [dispose] and [flushAll] publish what is still waiting.
 */
class MarkController(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val roomId: RoomId,
    private val onError: (String) -> Unit,
) {
    private val _marks = MutableStateFlow<Map<MarkKey, Mark>>(emptyMap())
    val marks: StateFlow<Map<MarkKey, Mark>> = _marks.asStateFlow()

    /** Sets the local account's [key] reaction on [target]; [published] is whether the core shows it now. */
    fun setReaction(target: MessageId, key: String, add: Boolean, published: Boolean) =
        set(MarkKey.Reaction(target, key), add, published)

    /** Pins or unpins [target]; [published] is whether the core shows it pinned now. */
    fun setPin(target: MessageId, add: Boolean, published: Boolean) = set(MarkKey.Pin(target), add, published)

    /** Publishes everything still waiting, now. */
    suspend fun flushAll() {
        _marks.value.keys.forEach { flush(it) }
    }

    /** Publishes what is waiting; it runs in the controller's scope, which must outlive the screen. */
    fun dispose() {
        scope.launch { flushAll() }
    }

    private fun set(key: MarkKey, desired: Boolean, published: Boolean) {
        val timer = timerFor(key)
        var replaced: Job? = null
        _marks.update { marks ->
            val old = marks[key]
            replaced = old?.timer
            marks + (key to Mark(old?.baseline ?: published, desired, timer))
        }
        replaced?.cancel()
        timer.start()
    }

    private fun timerFor(key: MarkKey): Job = scope.launch(start = CoroutineStart.LAZY) {
        delay(MARK_WINDOW)
        // Apart from the timer, so that a later change replacing and cancelling it cannot cut the publish short.
        scope.launch { flush(key) }
    }

    private suspend fun flush(key: MarkKey) {
        val settle = timerFor(key)
        var claimed: Mark? = null
        _marks.update { marks ->
            claimed = null
            val mark = marks[key] ?: return@update marks
            if (mark.desired == mark.baseline) return@update marks - key
            claimed = mark
            marks + (key to Mark(baseline = mark.desired, desired = mark.desired, timer = settle))
        }
        val mark = claimed
        if (mark == null) {
            settle.cancel()
            return
        }
        mark.timer.cancel()
        settle.start()
        val result = runGuarded { publish(key, mark.desired) }
        val failure = when (val r = result.getOrNull()) {
            Outcome.Published -> null
            is Outcome.Refused -> RefusalText.send(r.reason)
            null -> getString(Res.string.marks_publish_failed)
        }
        if (failure != null) {
            revert(key, mark.desired)
            onError(failure)
        }
    }

    /** The publish of [attempted] failed: the core still shows its opposite. */
    private fun revert(key: MarkKey, attempted: Boolean) {
        _marks.update { marks ->
            val current = marks[key] ?: return@update marks
            if (current.desired == attempted) marks - key else marks + (key to current.copy(baseline = !attempted))
        }
    }

    private suspend fun publish(key: MarkKey, add: Boolean): Outcome<SendRefusal> = when (key) {
        is MarkKey.Reaction -> messaging.react(roomId, key.target, key.key, add)
        is MarkKey.Pin -> messaging.pin(roomId, key.target, add)
    }
}
