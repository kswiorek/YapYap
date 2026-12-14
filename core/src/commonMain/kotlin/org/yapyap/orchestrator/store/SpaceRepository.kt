package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.persistence.Space_offers
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * A space's catalog as the control room's fold derived it: the rooms it lists with their type, the per-role
 * access of each room, the live custom roles with who holds them, and the rooms whose archive the catalog intends (the desired state, before the link
 * rule and the rooms' own folds are applied).
 */
internal data class SpaceCatalog(
    val links: Map<RoomId, RoomType>,
    val access: Map<Pair<RoomId, RoleId>, Set<AccessBit>>,
    val archivedRooms: Set<RoomId>,
    /** Accounts that handed the space over (the link rule's pending-handover case). */
    val formerOwners: Set<AccountId>,
    /** The live custom roles in creation order; the default role is implicit and never listed. */
    val roles: List<RoleId>,
    /** The custom roles each member holds; an account with none has no entry. */
    val assignments: Map<AccountId, Set<RoleId>>,
)

/**
 * An invitation to a space this device received and has not acted on: the inviter's view of the control room
 * and of each listed room, the accounts to ask for the history, and the space's name as the inviter showed it.
 */
internal data class StoredSpaceOffer(
    val spaceId: SpaceId,
    val inviter: AccountId,
    val controlParents: List<MessageId>,
    val roomParents: Map<RoomId, List<MessageId>>,
    val candidates: List<AccountId>,
    val nameHint: String?,
    val receivedAt: Instant,
)

/** Orchestrator-owned storage of the space catalog tables and the device-local offer inbox. */
internal interface SpaceRepository {
    /** The stored catalog of [spaceId]; an empty catalog when nothing is stored. */
    suspend fun catalogOf(spaceId: SpaceId): SpaceCatalog

    /** The spaces whose catalog lists [roomId]. */
    suspend fun spacesLinking(roomId: RoomId): List<SpaceId>

    /** Stores [offer], replacing an earlier offer of the same inviter for the same space. The writer is the space offer inbox. */
    suspend fun upsertOffer(offer: StoredSpaceOffer)

    /** Every stored offer, oldest first. */
    suspend fun offers(): List<StoredSpaceOffer>

    suspend fun offer(spaceId: SpaceId, inviter: AccountId): StoredSpaceOffer?

    suspend fun deleteOffer(spaceId: SpaceId, inviter: AccountId)

    /** Drops every inviter's offer for [spaceId]. */
    suspend fun deleteOffersOf(spaceId: SpaceId)

    /** Drops the offers received before [instant]; returns how many went. */
    suspend fun deleteOffersReceivedBefore(instant: Instant): Int
}

internal class DefaultSpaceRepository(
    private val database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : SpaceRepository {
    /**
     * Replaces [spaceId]'s catalog (links, per-role access, custom roles and their assignments) with [catalog], on the calling database thread and
     * joining the caller's transaction. The writer is the room projector, in the commit of the space's control room.
     */
    fun replaceCatalogNow(spaceId: SpaceId, catalog: SpaceCatalog) {
        val queries = database.spaceQueries
        database.transaction {
            queries.deleteCatalogLinks(spaceId)
            queries.deleteCatalogAccess(spaceId)
            queries.deleteFormerOwners(spaceId)
            queries.deleteCatalogRoles(spaceId)
            queries.deleteCatalogAssignments(spaceId)
            for (roleId in catalog.roles) queries.insertCatalogRole(spaceId, roleId)
            for ((account, held) in catalog.assignments) {
                for (roleId in held) queries.insertCatalogAssignment(spaceId, roleId, account)
            }
            for (owner in catalog.formerOwners) queries.insertFormerOwner(spaceId, owner)
            for ((roomId, type) in catalog.links) {
                queries.insertCatalogLink(spaceId, roomId, type, roomId in catalog.archivedRooms)
            }
            for ((key, bits) in catalog.access) {
                queries.insertCatalogAccess(spaceId, key.first, key.second, AccessBit.maskOf(bits).toLong())
            }
        }
        AppLog.debug(
            component = LogComponent.DATABASE,
            event = LogEvent.SPACE_CATALOG_REPLACED,
            message = "Replaced space catalog",
            fields = mapOf(
                "spaceId" to spaceId,
                "roomCount" to catalog.links.size,
            ),
        )
    }

    override suspend fun catalogOf(spaceId: SpaceId): SpaceCatalog =
        withContext(dbDispatcher) {
            val queries = database.spaceQueries
            val links = queries.selectCatalogLinks(spaceId).executeAsList()
            SpaceCatalog(
                links = links.associate { it.room_id to it.room_type },
                access = queries.selectCatalogAccess(spaceId).executeAsList()
                    .associate { (it.room_id to it.role_id) to AccessBit.setOf(it.bits.toInt()) },
                archivedRooms = links.filter { it.archived_intent }.mapTo(LinkedHashSet()) { it.room_id },
                formerOwners = queries.selectFormerOwners(spaceId).executeAsList().toSet(),
                roles = queries.selectCatalogRoles(spaceId).executeAsList(),
                assignments = queries.selectCatalogAssignments(spaceId).executeAsList()
                    .groupBy({ it.account_id }, { it.role_id })
                    .mapValues { it.value.toSet() },
            )
        }

    override suspend fun spacesLinking(roomId: RoomId): List<SpaceId> =
        withContext(dbDispatcher) {
            database.spaceQueries.selectSpacesLinking(roomId).executeAsList()
        }

    override suspend fun upsertOffer(offer: StoredSpaceOffer) {
        withContext(dbDispatcher) {
            database.spaceQueries.upsertOffer(
                spaceId = offer.spaceId,
                inviter = offer.inviter,
                controlParents = encodeIds(offer.controlParents),
                roomParents = encodeRoomParents(offer.roomParents),
                candidates = encodeAccounts(offer.candidates),
                nameHint = offer.nameHint,
                receivedAt = offer.receivedAt,
            )
        }
    }

    override suspend fun offers(): List<StoredSpaceOffer> =
        withContext(dbDispatcher) {
            database.spaceQueries.selectOffers().executeAsList().map(::offerFrom)
        }

    override suspend fun offer(spaceId: SpaceId, inviter: AccountId): StoredSpaceOffer? =
        withContext(dbDispatcher) {
            database.spaceQueries.selectOffer(spaceId, inviter).executeAsOneOrNull()?.let(::offerFrom)
        }

    override suspend fun deleteOffer(spaceId: SpaceId, inviter: AccountId) {
        withContext(dbDispatcher) { database.spaceQueries.deleteOffer(spaceId, inviter) }
    }

    override suspend fun deleteOffersOf(spaceId: SpaceId) {
        withContext(dbDispatcher) { database.spaceQueries.deleteOffersOfSpace(spaceId) }
    }

    override suspend fun deleteOffersReceivedBefore(instant: Instant): Int =
        withContext(dbDispatcher) {
            val removed = database.spaceQueries.deleteOffersReceivedBefore(instant).value.toInt()
            if (removed > 0) {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.SPACE_OFFERS_EXPIRED,
                    message = "Dropped expired space offers",
                    fields = mapOf("count" to removed),
                )
            }
            removed
        }

    private fun offerFrom(row: Space_offers): StoredSpaceOffer = StoredSpaceOffer(
        spaceId = row.space_id,
        inviter = row.inviter_account_id,
        controlParents = decodeIds(row.control_parents),
        roomParents = decodeRoomParents(row.room_parents),
        candidates = decodeAccounts(row.candidates),
        nameHint = row.name_hint,
        receivedAt = row.received_at,
    )

    private fun encodeIds(ids: List<MessageId>): ByteArray {
        val writer = ByteWriter(4 + ids.size * Uuid.SIZE_BYTES)
        writeIds(writer, ids)
        return writer.toByteArray()
    }

    private fun decodeIds(bytes: ByteArray): List<MessageId> {
        val reader = ByteReader(bytes)
        val ids = reader.readMessageIdList(MAX_WIRE_ID_LIST)
        reader.requireFullyRead()
        return ids
    }

    private fun encodeRoomParents(roomParents: Map<RoomId, List<MessageId>>): ByteArray {
        val writer = ByteWriter(64)
        writer.writeInt(roomParents.size)
        for ((roomId, ids) in roomParents) {
            writer.writeUuid(roomId.value)
            writeIds(writer, ids)
        }
        return writer.toByteArray()
    }

    private fun decodeRoomParents(bytes: ByteArray): Map<RoomId, List<MessageId>> {
        val reader = ByteReader(bytes)
        val count = reader.readCount(MAX_WIRE_ID_LIST, Uuid.SIZE_BYTES + Int.SIZE_BYTES)
        val parents = LinkedHashMap<RoomId, List<MessageId>>()
        repeat(count) {
            val roomId = RoomId(reader.readUuid())
            parents[roomId] = reader.readMessageIdList(MAX_WIRE_ID_LIST)
        }
        reader.requireFullyRead()
        return parents
    }

    private fun encodeAccounts(accounts: List<AccountId>): ByteArray {
        val writer = ByteWriter(64)
        writer.writeInt(accounts.size)
        for (account in accounts) writer.writeString(account.id)
        return writer.toByteArray()
    }

    private fun decodeAccounts(bytes: ByteArray): List<AccountId> {
        val reader = ByteReader(bytes)
        val count = reader.readCount(MAX_WIRE_ID_LIST, Short.SIZE_BYTES)
        val accounts = List(count) { AccountId(reader.readString()) }
        reader.requireFullyRead()
        return accounts
    }

    private fun writeIds(writer: ByteWriter, ids: List<MessageId>) {
        writer.writeInt(ids.size)
        for (id in ids) writer.writeMessageId(id)
    }
}
