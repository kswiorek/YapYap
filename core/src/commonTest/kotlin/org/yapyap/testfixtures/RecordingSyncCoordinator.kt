package org.yapyap.testfixtures

import kotlinx.coroutines.CoroutineScope
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

/** One [SyncCoordinator.requestFrontierSync] call. */
internal data class SyncRequest(
    val roomId: RoomId,
    val tips: List<MessageId>,
    val senderAccount: AccountId?,
    val candidates: Set<AccountId>,
    val atOnce: Boolean = false,
)

internal class RecordingSyncCoordinator : SyncCoordinator {
    val requests = mutableListOf<SyncRequest>()

    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun requestFrontierSync(
        roomId: RoomId,
        tips: List<MessageId>,
        senderAccount: AccountId?,
        candidates: Set<AccountId>,
        atOnce: Boolean,
    ) {
        requests += SyncRequest(roomId, tips, senderAccount, candidates, atOnce)
    }

    override suspend fun refreshCandidatesFor(roomId: RoomId) = Unit
}
