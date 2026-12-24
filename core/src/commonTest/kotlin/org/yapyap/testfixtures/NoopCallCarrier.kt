package org.yapyap.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.PeerConnectionState
import kotlin.time.Duration

/** Call carrier that never receives or sends presence; for tests that never exercise calls. */
internal open class NoopCallCarrier : CallCarrier {
    override val inbound: Flow<CallInbound> = emptyFlow()

    override suspend fun sendPresence(
        targets: Collection<AccountId>,
        presence: SystemPayload.CallPresence,
        ringingFor: Duration?,
    ) = Unit

    override fun setOutgoingMedia(routes: Map<LocalSourceId, Set<CallHandle>>) = Unit

    override val inboundStreams: StateFlow<Map<CallHandle, Map<RemoteStreamId, SourceKind>>> =
        MutableStateFlow(emptyMap())

    override val connections: StateFlow<Map<CallHandle, PeerConnectionState>> = MutableStateFlow(emptyMap())

    override val audioLevels: StateFlow<CallAudioLevels> = MutableStateFlow(CallAudioLevels.NONE)

    override fun inputLevel(): Flow<Double> = emptyFlow()
}
