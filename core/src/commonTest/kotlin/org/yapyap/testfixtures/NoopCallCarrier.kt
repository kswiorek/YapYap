package org.yapyap.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.CallCarrier
import org.yapyap.routing.router.CallInbound

/** Call carrier that never receives or sends presence; for tests that never exercise calls. */
internal open class NoopCallCarrier : CallCarrier {
    override val inbound: Flow<CallInbound> = emptyFlow()

    override suspend fun sendPresence(targets: Collection<AccountId>, presence: SystemPayload.CallPresence) = Unit
}
