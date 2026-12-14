package org.yapyap.testfixtures

import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import kotlin.time.Instant

/** In-memory [SpaceRepository]: [replaceCatalog] swaps a space's catalog whole, offers are keyed by (space, inviter). */
internal class FakeSpaceRepository : SpaceRepository {
    val catalogs = mutableMapOf<SpaceId, SpaceCatalog>()
    private val offers = mutableMapOf<Pair<SpaceId, AccountId>, StoredSpaceOffer>()

    fun replaceCatalog(spaceId: SpaceId, catalog: SpaceCatalog) {
        catalogs[spaceId] = catalog
    }

    override suspend fun catalogOf(spaceId: SpaceId): SpaceCatalog =
        catalogs[spaceId] ?: SpaceCatalog(emptyMap(), emptyMap(), emptySet(), emptySet(), emptyList(), emptyMap())

    override suspend fun spacesLinking(roomId: RoomId): List<SpaceId> =
        catalogs.filterValues { roomId in it.links }.keys.toList()

    override suspend fun upsertOffer(offer: StoredSpaceOffer) {
        offers[offer.spaceId to offer.inviter] = offer
    }

    override suspend fun offers(): List<StoredSpaceOffer> = offers.values.sortedBy { it.receivedAt }

    override suspend fun offer(spaceId: SpaceId, inviter: AccountId): StoredSpaceOffer? = offers[spaceId to inviter]

    override suspend fun deleteOffer(spaceId: SpaceId, inviter: AccountId) {
        offers.remove(spaceId to inviter)
    }

    override suspend fun deleteOffersOf(spaceId: SpaceId) {
        offers.keys.removeAll { it.first == spaceId }
    }

    override suspend fun deleteOffersReceivedBefore(instant: Instant): Int {
        val old = offers.filterValues { it.receivedAt < instant }.keys
        offers.keys.removeAll(old)
        return old.size
    }
}
