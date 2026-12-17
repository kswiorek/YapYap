package org.yapyap.orchestrator

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.Presence

/**
 * The node's [LocalTransportStatus] and [DirectLinkStatus], as the router's [Presence] folds them.
 * Transitions are logged for headless operators (this — plus the log — is their status
 * UX); bootstrap percentages alone don't log, only a new kind or problem.
 */
internal class TransportStatusMonitor(
    private val presence: Presence,
) {
    val status: StateFlow<LocalTransportStatus> get() = presence.localTransportStatus
    val directLink: StateFlow<DirectLinkStatus> get() = presence.directLinkStatus

    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job = scope.launch {
            var previous: LocalTransportStatus? = null
            presence.localTransportStatus.collect { status ->
                val before = previous
                previous = status
                if (status == before) return@collect
                val sameKind = before != null && status::class == before::class &&
                        status.problemOrNull() == before.problemOrNull() &&
                        (status as? LocalTransportStatus.Recovering)?.action ==
                        (before as? LocalTransportStatus.Recovering)?.action
                if (!sameKind) {
                    AppLog.info(
                        component = LogComponent.ORCHESTRATOR,
                        event = LogEvent.SESSION_STATE_CHANGED,
                        message = "Local transport status changed",
                        fields = mapOf("transportStatus" to status),
                    )
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
