package org.yapyap.orchestrator.runtime.space

import kotlinx.coroutines.CoroutineScope
import org.yapyap.orchestrator.space.SpaceReconciler
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.SpaceOfferPayload

/** An offer the service sent, in the same journal as the writes so a test can read the order of both. */
internal data class SentOffer(val target: AccountId, val offer: SpaceOfferPayload.Offer)

/** A reconcile pass the service requested, in the same journal as the writes. */
internal data class Reconciled(val spaceId: SpaceId)

/**
 * Records each requested pass in [journal]; the room events a real pass writes are the reconciler's own tests, so
 * a test that needs them stands in for the pass with [onReconcile].
 */
internal class RecordingSpaceReconciler(private val journal: MutableList<Any>) : SpaceReconciler {
    var onReconcile: suspend (SpaceId) -> Unit = {}

    override fun start(scope: CoroutineScope) = Unit

    override suspend fun stop() = Unit

    override suspend fun reconcile(spaceId: SpaceId) {
        journal += Reconciled(spaceId)
        onReconcile(spaceId)
    }
}
