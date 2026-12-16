package org.yapyap.orchestrator.space

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.routing.message.port.SpaceOfferVerdict
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/**
 * Expiry runs once at [start] and then every [OrchestratorConfig.maintenanceInterval]; the lifetime and the
 * interval are read from [config] each time, so a changed network setting applies at the next pass.
 */
internal class DefaultSpaceOfferInbox(
    private val spaceRepository: SpaceRepository,
    private val roomRepository: RoomRepository,
    private val identity: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
    private val clock: Clock,
) : SpaceOfferInbox {
    private val offerFlow = MutableStateFlow<List<StoredSpaceOffer>>(emptyList())
    override val offers: StateFlow<List<StoredSpaceOffer>> = offerFlow.asStateFlow()

    @Volatile
    private var job: Job? = null

    override fun start(scope: CoroutineScope) {
        if (job != null) return
        job = scope.launch {
            while (coroutineContext.isActive) {
                guarded(
                    component = LogComponent.ORCHESTRATOR,
                    event = LogEvent.SPACE_OFFERS_EXPIRED,
                    message = "Space offer expiry failed",
                ) { expire() }
                delay(config.value.maintenanceInterval)
            }
        }
    }

    override suspend fun stop() {
        job?.cancel()
        job = null
    }

    override suspend fun receive(offer: SpaceOfferPayload.Offer, fromAccount: AccountId): SpaceOfferVerdict {
        if (job == null) return SpaceOfferVerdict.NotReady
        if (identity.getAccountStatus(fromAccount) != IdentityStatus.ACTIVE) {
            ignore(offer, fromAccount, "Dropped a space offer from an unknown or banned account")
            return SpaceOfferVerdict.Processed
        }
        if (offer.spaceId.roomId == RoomId.GLOBAL) {
            ignore(offer, fromAccount, "Dropped a space offer naming GLOBAL as the space")
            return SpaceOfferVerdict.Processed
        }
        val local = localIdentity.getLocalAccountId()
        if (roomRepository.memberRowOf(offer.spaceId.roomId, local)?.status == RoomMemberStatus.ACTIVE) {
            ignore(offer, fromAccount, "Dropped a space offer for a space already joined")
            return SpaceOfferVerdict.Processed
        }
        spaceRepository.upsertOffer(
            StoredSpaceOffer(
                spaceId = offer.spaceId,
                inviter = fromAccount,
                controlParents = offer.controlParents,
                roomParents = offer.roomParents.associate { it.roomId to it.parents },
                candidates = offer.candidates,
                nameHint = offer.nameHint,
                receivedAt = clock.now(),
            ),
        )
        offerFlow.value = evictOverflow()
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.SPACE_OFFER_RECEIVED,
            message = "Stored a space offer",
            fields = mapOf("spaceId" to offer.spaceId.roomId, "inviter" to fromAccount),
        )
        return SpaceOfferVerdict.Processed
    }

    private fun ignore(offer: SpaceOfferPayload.Offer, fromAccount: AccountId, message: String) {
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.SPACE_OFFER_RECEIVED,
            message = message,
            fields = mapOf("spaceId" to offer.spaceId.roomId, "inviter" to fromAccount),
        )
    }

    /**
     * Keeps the newest [OrchestratorConfig.maxSpaceOffersPerInviter] offers of each inviter, then the newest
     * [OrchestratorConfig.maxSpaceOffersTotal] overall, and returns the offers kept, oldest first like the store.
     */
    private suspend fun evictOverflow(): List<StoredSpaceOffer> {
        val limits = config.value
        val newestFirst = spaceRepository.offers().asReversed()
        val perInviter = HashMap<AccountId, Int>()
        val kept = newestFirst.filter {
            val seen = (perInviter[it.inviter] ?: 0) + 1
            perInviter[it.inviter] = seen
            seen <= limits.maxSpaceOffersPerInviter
        }
        val evicted = (newestFirst - kept.toSet()) + kept.drop(limits.maxSpaceOffersTotal)
        for (offer in evicted) spaceRepository.deleteOffer(offer.spaceId, offer.inviter)
        return kept.take(limits.maxSpaceOffersTotal).asReversed()
    }

    override suspend fun dismiss(spaceId: SpaceId, inviter: AccountId) {
        spaceRepository.deleteOffer(spaceId, inviter)
        refresh()
    }

    private suspend fun refresh() {
        offerFlow.value = spaceRepository.offers()
    }

    private suspend fun expire() {
        val removed = spaceRepository.deleteOffersReceivedBefore(clock.now() - config.value.spaceOfferLifetime)
        if (removed > 0) {
            AppLog.info(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.SPACE_OFFERS_EXPIRED,
                message = "Expired space offers",
                fields = mapOf("count" to removed),
            )
        }
        refresh()
    }

}
