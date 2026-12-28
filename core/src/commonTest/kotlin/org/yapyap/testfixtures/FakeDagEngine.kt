package org.yapyap.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.VerificationStateChange
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload

/** [DagEngine] whose [verificationStateChanges] are driven by [emit]; the boot sweep finds nothing to change. */
internal class FakeDagEngine : DagEngine {
    private val _changes = MutableSharedFlow<VerificationStateChange>(extraBufferCapacity = 64)
    override val verificationStateChanges: Flow<VerificationStateChange> = _changes.asSharedFlow()

    private val _appended = MutableSharedFlow<DagPayload>(extraBufferCapacity = 64)
    override val appended: Flow<DagPayload> = _appended.asSharedFlow()

    fun emitAppended(payload: DagPayload) {
        _appended.tryEmit(payload)
    }

    fun emit(change: VerificationStateChange) {
        _changes.tryEmit(change)
    }

    override suspend fun append(roomId: RoomId, draft: MessageDraft): DagPayload = error("not used")

    override suspend fun createRoom(draft: RoomCreatedDraft): DagPayload.RoomEvent = error("not used")
    override suspend fun ensureDirectGenesis(other: AccountId): DagPayload.RoomEvent? = error("not used")
    override suspend fun ensureSelfGenesis(): DagPayload.RoomEvent? = error("not used")
    override suspend fun appendJoin(roomId: RoomId, parents: List<MessageId>): DagPayload.RoomEvent = error("not used")
    override suspend fun ingest(payload: DagPayload): IngestResult? = error("not used")

    override suspend fun reverifyPendingFor(deviceId: PeerId): List<VerificationStateChange> = error("not used")
    override suspend fun reverifyAllPending(): List<VerificationStateChange> = error("not used")
    override suspend fun reverifyAllUnsupported(): List<VerificationStateChange> = emptyList()
}
