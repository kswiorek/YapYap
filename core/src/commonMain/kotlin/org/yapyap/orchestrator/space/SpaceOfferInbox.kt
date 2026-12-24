package org.yapyap.orchestrator.space

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.SpaceId
import org.yapyap.routing.message.port.SpaceOfferIntake

/**
 * The device-local inbox of space invitations (docs/modules/spaces/spaces.md decisions I12, I13). An offer is a hint
 * from an account the network knows: it is stored, shown, and acted on only by the user, and what it names is
 * fetched and verified through the ordinary sync path. One offer per (space, inviter); a newer offer from the
 * same inviter replaces the older one.
 *
 * [receive] stores an offer from an ACTIVE account before the packet is acknowledged, and answers
 * [org.yapyap.routing.message.port.SpaceOfferVerdict.NotReady] while the inbox is not started. An offer is ignored when
 * its space is already joined here. The inbox is bounded per inviter and in total; the oldest offers make room.
 *
 * An offer leaves the inbox when it is dismissed — by the user, or by the reconciler once it has written every
 * join — or after the configured offer lifetime.
 */
internal interface SpaceOfferInbox : SpaceOfferIntake {
    /** The stored offers, oldest first; refreshed after every change. */
    val offers: StateFlow<List<StoredSpaceOffer>>

    /** Loads the stored offers, drops the expired ones, and keeps dropping them on a fixed cadence. */
    fun start(scope: CoroutineScope)

    suspend fun stop()

    /** Removes the offer [inviter] made for [spaceId]. */
    suspend fun dismiss(spaceId: SpaceId, inviter: AccountId)
}
