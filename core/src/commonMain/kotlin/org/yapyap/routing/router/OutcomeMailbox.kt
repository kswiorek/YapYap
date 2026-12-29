package org.yapyap.routing.router

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded

/**
 * A service's inbox for the outbox outcomes it owns. The router's single outcome collector
 * hands each outcome to the mailbox of the service owning its tag kind
 * ([org.yapyap.routing.store.OutboxTag.Kind]); the service consumes its mailbox in its own loop,
 * so a slow consumer never blocks the collector and never delays another service's outcomes.
 */
internal class OutcomeMailbox {
    private val channel = Channel<OutboxOutcome>(Channel.UNLIMITED)

    /** Never blocks, never suspends: called on the router's single outcome collector. */
    fun offer(outcome: OutboxOutcome) {
        channel.trySend(outcome)
    }

    fun runIn(
        scope: CoroutineScope,
        component: LogComponent,
        onOutcome: suspend (OutboxOutcome) -> Unit,
    ): Job = scope.launch {
        for (outcome in channel) {
            guarded(
                component,
                LogEvent.OUTBOX_PROCESS_FAILED,
                "Failed to handle an outbox outcome",
                fields = mapOf("tag" to outcome.tag),
            ) {
                onOutcome(outcome)
            }
        }
    }
}
