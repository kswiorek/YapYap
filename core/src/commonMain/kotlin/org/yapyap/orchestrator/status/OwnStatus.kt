package org.yapyap.orchestrator.status

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.protocol.ShownStatus
import org.yapyap.routing.router.Presence

/**
 * What this device says of its user to everyone else (docs/modules/shown-status.md §2): from how it is used, whether
 * it is in a call, and the status the user chose. It is information only; nothing in the core is sent, held back or
 * alerted by it.
 */
internal class OwnStatus(
    private val presence: Presence,
    private val deviceUse: StateFlow<DeviceUse?>,
    /** The status the user chose for the account, online being the automatic one; null until it is read. */
    private val chosen: Flow<ShownStatus?>,
    private val inCall: Flow<Boolean>,
    private val config: StateFlow<OrchestratorConfig>,
) {
    private val _status = MutableStateFlow<ShownStatus?>(null)

    /** What this device says; null until the chosen status is read, before which it says nothing. */
    val status: StateFlow<ShownStatus?> = _status.asStateFlow()

    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            combine(settledUse(), chosen.filterNotNull(), inCall, ::statusOf).distinctUntilChanged().collect {
                _status.value = it
                presence.show(it)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** [deviceUse], where a phone that leaves the screen counts as used a while longer, so that switching apps doesn't show. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun settledUse(): Flow<DeviceUse?> = flow {
        var settled: DeviceUse? = null
        val settling = deviceUse.transformLatest { use ->
            if (settled == DeviceUse.IN_USE && use == DeviceUse.BACKGROUND) delay(config.value.statusLeaveDelay)
            settled = use
            emit(use)
        }
        emitAll(settling)
    }
}

private fun statusOf(use: DeviceUse?, chosen: ShownStatus, inCall: Boolean): ShownStatus {
    if (chosen == ShownStatus.OFFLINE || inCall) return chosen
    return when (use) {
        DeviceUse.IN_USE -> chosen
        DeviceUse.IDLE, DeviceUse.LOCKED -> ShownStatus.AWAY
        DeviceUse.BACKGROUND, null -> ShownStatus.OFFLINE
    }
}
