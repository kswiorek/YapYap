package org.yapyap.orchestrator

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.routing.router.Presence

/**
 * The node's [LocalTransportStatus], lifted from the router's [Router.localLinkStatus], and its
 * [DirectLinkStatus], lifted from [Presence.directReach].
 * Transitions are logged for headless operators (this — plus the log — is their status
 * UX); bootstrap percentages alone don't log, only a new kind or problem.
 */
internal class TransportStatusMonitor(
    private val presence: Presence,
) {
    private val _status = MutableStateFlow(INITIAL_TRANSPORT_STATUS)
    val status: StateFlow<LocalTransportStatus> = _status.asStateFlow()

    private val _directLink = MutableStateFlow(DirectLinkStatus.UNKNOWN)
    val directLink: StateFlow<DirectLinkStatus> = _directLink.asStateFlow()

    private var torJob: Job? = null
    private var directJob: Job? = null

    fun start(scope: CoroutineScope) {
        directJob = scope.launch {
            presence.directReach.map { it.toDirectLinkStatus() }.collect { _directLink.value = it }
        }
        torJob = scope.launch {
            presence.localLinkStatus.map { it.toTransportStatus() }.collect { status ->
                val previous = _status.value
                if (status == previous) return@collect
                _status.value = status
                val sameKind = status::class == previous::class &&
                        status.problemOrNull() == previous.problemOrNull() &&
                        (status as? LocalTransportStatus.Recovering)?.action ==
                        (previous as? LocalTransportStatus.Recovering)?.action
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
        torJob?.cancel()
        torJob = null
        directJob?.cancel()
        directJob = null
    }
}
