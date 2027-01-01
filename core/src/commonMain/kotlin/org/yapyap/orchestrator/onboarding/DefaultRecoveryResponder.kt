package org.yapyap.orchestrator.onboarding

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.Intro
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.routing.router.BootstrapCarrier
import org.yapyap.routing.router.Presence

/**
 * Standing recovery responder: relays authenticated [RecoveryRequest]s as chain AddDevices and
 * replies with an AEAD intro. Stateless — the request's secret protects the reply once and is
 * never persisted, so concurrent requests can't clobber each other. Policy (decline/defer)
 * already ran in the inbound handler; only admitted requests reach here.
 *
 * The AddDevice itself goes through the [GlobalEventProjector] (append, fold, broadcast);
 * the responder only sends the intro afterwards.
 */
internal class DefaultRecoveryResponder(
    private val bootstrapCarrier: BootstrapCarrier,
    private val presence: Presence,
    private val identityReader: IdentityReader,
    private val messageRepository: MessageRepository,
    private val localDeviceType: DeviceType,
    private val projector: GlobalEventProjector,
) : RecoveryResponder {

    private var collectJob: Job? = null

    override fun start(scope: CoroutineScope) {
        collectJob = scope.launch {
            bootstrapCarrier.bootstrapPackets.collect { event ->
                val request = event.payload as? RecoveryRequest ?: return@collect
                onRecoveryRequest(request)
            }
        }
    }

    override suspend fun stop() {
        collectJob?.cancel()
    }

    private suspend fun onRecoveryRequest(request: RecoveryRequest) {
        // Append before replying: the intro's dagHead must already include the requester's
        // AddDevice, so the newcomer syncs and finds itself in the chain. Not ready (this device
        // unconfirmed, or GLOBAL unchainable): no intro, and the requester has to ask again.
        val genesis = projector.genesisHash() ?: return logNotAnswered(request, "no confirmed network yet")
        try {
            appendRecoveryAddDevice(request)
        } catch (e: DagException) {
            return logNotAnswered(request, e.message)
        }

        val ownAccount = identityReader.getLocalAccountIdentity()
            ?: error("responder has no local account")
        val ownDevice = identityReader.getLocalDeviceIdentity()
            ?: error("responder has no local device")
        val torEndpoint = presence.localTorEndpoint()
        bootstrapCarrier.sendBootstrap(
            Intro(
                account = ownAccount,
                device = ownDevice,
                deviceType = localDeviceType,
                torEndpoint = torEndpoint,
                dagHeadTipIds = messageRepository.findRoomFrontier(RoomId.GLOBAL).take(MAX_WIRE_ID_LIST)
                    .map { it.payload.messageId },
                genesis = genesis,
            ),
            target = request.device.deviceId,
            targetEndpoint = request.torEndpoint,
            sharedSecret = request.sharedSecret,
        )
    }

    private fun logNotAnswered(request: RecoveryRequest, reason: String?) {
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.APPEND_REFUSED,
            message = "Recovery request not answered while syncing",
            fields = mapOf("device" to request.device.deviceId, "reason" to reason),
        )
    }

    private suspend fun appendRecoveryAddDevice(request: RecoveryRequest) {
        projector.publishRelayedDevice(request)
    }
}
