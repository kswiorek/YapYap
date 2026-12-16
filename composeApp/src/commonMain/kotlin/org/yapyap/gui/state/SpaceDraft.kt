package org.yapyap.gui.state

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus


/**
 * The edits of the manage dialog, held locally until saved. It starts as a copy of the space ([baseline]); every
 * change returns a new draft, and [diff] is what differs from the baseline, so a save writes only the user's own
 * changes, even if other admins changed the space meanwhile. [roles] are the custom roles, highest first, new ones
 * included under a temporary id; a role removed from the list is deleted by the save.
 *
 * Access bits are a union (a member holds the default role's bits plus those of the roles it holds), and the See bit
 * ([AccessBit.READ]) gates the others in a room: the default role's Write, React and Pin work only while it sees the
 * room, a custom role's while it or the default role does. Turning See off clears the bits it gates.
 */
data class SpaceDraft(
    val baseline: SpaceDetails,
    val name: String,
    val description: String,
    /** Whether any member may share an invite ([JoinPolicy.OPEN]) or only admins invite. */
    val joinPolicy: JoinPolicy,
    /** The pictures to change, by media key; a key left out stays as the space has it. Set through [withMedia], which keeps it free of no-ops. */
    val media: Map<String, ProfileImageChange>,
    /**
     * The pictures a stopped save wrote that the baseline does not hold yet, by media key, as the prepared files the
     * user chose. Display only: they are never part of [diff] or [dirty], and the next save does not write them again.
     */
    val writtenMedia: Map<String, FileSource>,
    val defaultRole: RoleDraft,
    val roles: List<RoleDraft>,
) {
    /** Whether the space can be saved as it stands: it needs a name. */
    val valid: Boolean get() = name.isNotBlank()

    val dirty: Boolean get() = !diff().isEmpty

    fun withName(name: String): SpaceDraft = copy(name = name)

    fun withDescription(description: String): SpaceDraft = copy(description = description)

    fun withJoinPolicy(joinPolicy: JoinPolicy): SpaceDraft = copy(joinPolicy = joinPolicy)

    /** The draft with every edit dropped, back at its baseline; the pictures a stopped save wrote stay shown. */
    fun reset(): SpaceDraft = of(baseline).copy(writtenMedia = writtenMedia)

    /**
     * Sets what the save does with the picture [key]; keeping it, or removing one the space does not have (neither in
     * the baseline nor written by a stopped save), drops the key from [media].
     */
    fun withMedia(key: String, change: ProfileImageChange): SpaceDraft {
        val absent = key !in baseline.media && key !in writtenMedia
        val nothing = change == ProfileImageChange.Keep || (change == ProfileImageChange.Remove && absent)
        return copy(media = if (nothing) media - key else media + (key to change))
    }

    fun role(roleId: RoleId): RoleDraft? =
        if (roleId == defaultRole.roleId) defaultRole else roles.firstOrNull { it.roleId == roleId }

    fun renamed(roleId: RoleId, name: String): SpaceDraft = updated(roleId) { it.copy(name = name) }

    fun coloured(roleId: RoleId, colour: String?): SpaceDraft = updated(roleId) { it.copy(colour = colour) }

    fun hoisted(roleId: RoleId, hoisted: Boolean): SpaceDraft = updated(roleId) { it.copy(hoisted = hoisted) }

    /** Adds a role named [name] with the temporary id [roleId] at the top, holding nothing. */
    fun withNewRole(roleId: RoleId, name: String): SpaceDraft =
        copy(roles = listOf(RoleDraft(roleId, name, null, false, emptyMap(), emptySet())) + roles)

    /** Drops the custom role; saving deletes it if it exists in the space. */
    fun withoutRole(roleId: RoleId): SpaceDraft = copy(roles = roles.filter { it.roleId != roleId })

    /** Moves the custom role one place up (higher) or down; nothing happens at the ends. */
    fun moved(roleId: RoleId, up: Boolean): SpaceDraft {
        val from = roles.indexOfFirst { it.roleId == roleId }
        val to = if (up) from - 1 else from + 1
        if (from < 0 || to !in roles.indices) return this
        return copy(roles = roles.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun withHolder(roleId: RoleId, accountId: AccountId, held: Boolean): SpaceDraft =
        updated(roleId) { it.copy(holders = if (held) it.holders + accountId else it.holders - accountId) }

    /** Whether the switch of [bit] on [roomId] for [roleId] can be used; See always can, the rest follow the See rule. */
    fun bitEnabled(roleId: RoleId, roomId: RoomId, bit: AccessBit): Boolean {
        val role = role(roleId) ?: return false
        return AccessToggles.enabled(role.bits(roomId) + defaultRole.bits(roomId), bit)
    }

    /** Sets [bit] of [roleId] on [roomId]; a bit its room's See rule disables cannot be turned on. */
    fun withBit(roleId: RoleId, roomId: RoomId, bit: AccessBit, on: Boolean): SpaceDraft {
        if (on && !bitEnabled(roleId, roomId, bit)) return this
        val changed = updated(roleId) {
            val bits = AccessToggles.toggled(it.bits(roomId), bit, on, inherited = defaultRole.bits(roomId))
            it.copy(access = it.access + (roomId to bits))
        }
        return if (bit == AccessBit.READ && !on) changed.clearedWhereUnseen(roomId) else changed
    }

    private fun clearedWhereUnseen(roomId: RoomId): SpaceDraft {
        fun cleared(role: RoleDraft): RoleDraft =
            role.copy(
                access = role.access + (roomId to AccessToggles.settled(
                    role.bits(roomId),
                    defaultRole.bits(roomId)
                ))
            )
        return copy(defaultRole = cleared(defaultRole), roles = roles.map(::cleared))
    }

    private fun updated(roleId: RoleId, change: (RoleDraft) -> RoleDraft): SpaceDraft =
        if (roleId == defaultRole.roleId) copy(defaultRole = change(defaultRole))
        else copy(roles = roles.map { if (it.roleId == roleId) change(it) else it })

    /** What differs from [baseline], as the writes of a save. */
    fun diff(): SpaceDiff {
        val baselineRoles = baseline.roles.associateBy { it.roleId }
        val baselineCustom = SpaceRoles.custom(baseline)
        val draftIds = roles.map { it.roleId }
        val existing = roles.filter { it.roleId in baselineRoles }
        val created = roles.filter { it.roleId !in baselineRoles }
        val existingOrderChanged =
            existing.map { it.roleId } != baselineCustom.map { it.roleId }.filter { it in draftIds }
        val orderKeys =
            if (existingOrderChanged || created.isNotEmpty()) FractionalOrder.reorder(
                SpaceRoles.orderKeys(baselineCustom),
                draftIds
            ) else emptyMap()

        val updates = (listOf(defaultRole) + existing).mapNotNull { role ->
            val fields = changedFields(role, baselineRoles.getValue(role.roleId)).toMutableMap()
            orderKeys[role.roleId]?.let { fields[SpaceMetadataKeys.ORDER] = it }
            if (fields.isEmpty()) null else RoleUpdate(role.roleId, fields)
        }
        val creations = created.map { role ->
            val fields = buildMap {
                metadataOf(role, hoistable = true).forEach { (key, value) -> if (value != null) put(key, value) }
                put(SpaceMetadataKeys.ORDER, orderKeys.getValue(role.roleId))
            }
            RoleCreation(role.roleId, fields)
        }

        val kept = listOf(defaultRole) + roles
        val accessChanges = kept.flatMap { role ->
            baseline.rooms.mapNotNull { room ->
                val before = baselineRoles[role.roleId]?.roomBits?.get(room.roomId).orEmpty()
                val after = role.bits(room.roomId)
                if (before == after) null else AccessChange(role.roleId, room.roomId, after)
            }
        }
        val holdersBefore = activeHolders(baseline)
        val assigned = mutableListOf<RoleHolding>()
        val unassigned = mutableListOf<RoleHolding>()
        for (role in roles) {
            val before = holdersBefore[role.roleId].orEmpty()
            role.holders.filter { it !in before }.forEach { assigned += RoleHolding(role.roleId, it) }
            before.filter { it !in role.holders }.forEach { unassigned += RoleHolding(role.roleId, it) }
        }
        return SpaceDiff(
            space = spaceFields(),
            joinPolicy = joinPolicy.takeIf { it != baseline.joinPolicy },
            media = media,
            created = creations,
            updated = updates,
            access = accessChanges,
            assigned = assigned,
            unassigned = unassigned,
            deleted = baselineCustom.map { it.roleId }.filter { it !in draftIds },
        )
    }

    /**
     * The draft after a save that stopped part-way. [written] are the writes that went through, with role ids as this
     * draft has them; [createdIds] maps each created role's temporary id to the id the space gave it. The baseline takes
     * the written changes as if they had been read back and the created roles get their real ids, so the next [diff]
     * is exactly the writes still to make: nothing written is written again and no role is created twice. A picture
     * that was replaced is not in the baseline until the space is read again (a real image cannot be built here), so
     * the draft keeps its prepared file in [writtenMedia] to go on showing it.
     */
    fun rebased(written: SpaceDiff, createdIds: Map<RoleId, RoleId>): SpaceDraft {
        fun real(roleId: RoleId): RoleId = createdIds[roleId] ?: roleId
        val metadata = applied(baseline.metadata, written.space)
        val removedPictures = written.media.filterValues { it == ProfileImageChange.Remove }.keys
        val views = LinkedHashMap<RoleId, SpaceRoleView>()
        baseline.roles.forEach { views[it.roleId] = it }
        for (creation in written.created) {
            val roleId = real(creation.roleId)
            views[roleId] = SpaceRoleView(roleId, creation.fields, emptyMap())
        }
        for (update in written.updated) {
            val view = views[update.roleId] ?: continue
            views[update.roleId] = view.copy(metadata = applied(view.metadata, update.fields))
        }
        for (change in written.access) {
            val roleId = real(change.roleId)
            val view = views[roleId] ?: continue
            views[roleId] = view.copy(roomBits = view.roomBits + (change.roomId to change.bits))
        }
        written.deleted.forEach { views.remove(it) }
        val assigned = written.assigned.map { RoleHolding(real(it.roleId), it.accountId) }.toSet()
        val unassigned = written.unassigned.toSet()
        val members = baseline.members.map { member ->
            val roles = member.roles +
                    assigned.filter { it.accountId == member.accountId }.map { it.roleId } -
                    unassigned.filter { it.accountId == member.accountId }.map { it.roleId }.toSet() -
                    written.deleted.toSet()
            member.copy(roles = roles)
        }
        val rebasedBaseline = baseline.copy(
            name = metadata[SpaceMetadataKeys.NAME] ?: baseline.name,
            metadata = metadata,
            joinPolicy = written.joinPolicy ?: baseline.joinPolicy,
            media = baseline.media - removedPictures,
            roles = views.values.toList(),
            members = members,
        )
        return copy(
            baseline = rebasedBaseline,
            media = media - written.media.keys,
            writtenMedia = writtenMedia - removedPictures + written.media.mapNotNull { (key, change) ->
                (change as? ProfileImageChange.Replace)?.let { key to it.file.source }
            },
            roles = roles.map { it.copy(roleId = real(it.roleId)) },
        )
    }

    private fun spaceFields(): Map<String, String?> = buildMap {
        val newName = name.trim()
        if (newName != baseline.name.trim()) put(SpaceMetadataKeys.NAME, newName)
        val newDescription = description.trim().ifEmpty { null }
        if (newDescription != baseline.metadata[SpaceMetadataKeys.DESCRIPTION]?.trim()?.ifEmpty { null }) {
            put(SpaceMetadataKeys.DESCRIPTION, newDescription)
        }
    }

    private fun changedFields(role: RoleDraft, before: SpaceRoleView): Map<String, String?> {
        val hoistable = role.roleId != defaultRole.roleId
        val old = metadataOf(roleDraftOf(before, emptySet()), hoistable)
        return metadataOf(role, hoistable).filter { (key, value) -> old[key] != value }
    }

    companion object {
        /** The draft of [details]: every edit still to make is empty. */
        fun of(details: SpaceDetails): SpaceDraft {
            val holders = activeHolders(details)
            val default = details.roles.first { it.roleId == details.defaultRoleId }
            return SpaceDraft(
                baseline = details,
                name = details.name,
                description = details.metadata[SpaceMetadataKeys.DESCRIPTION].orEmpty(),
                joinPolicy = details.joinPolicy,
                media = emptyMap(),
                writtenMedia = emptyMap(),
                defaultRole = roleDraftOf(default, emptySet()),
                roles = SpaceRoles.custom(details).map { roleDraftOf(it, holders[it.roleId].orEmpty()) },
            )
        }
    }
}

private fun roleDraftOf(view: SpaceRoleView, holders: Set<AccountId>) = RoleDraft(
    roleId = view.roleId,
    name = view.metadata[SpaceMetadataKeys.NAME].orEmpty(),
    colour = view.metadata[SpaceMetadataKeys.COLOUR],
    hoisted = SpaceRoles.hoisted(view),
    access = view.roomBits,
    holders = holders,
)

/** The metadata of [role] as written: absent values are null; the default role has no hoisting. */
private fun metadataOf(role: RoleDraft, hoistable: Boolean): Map<String, String?> = buildMap {
    put(SpaceMetadataKeys.NAME, role.name.trim().ifEmpty { null })
    put(SpaceMetadataKeys.COLOUR, role.colour)
    if (hoistable) put(SpaceMetadataKeys.HOIST, if (role.hoisted) "true" else null)
}

/** [metadata] with [fields] written over it; a null value removes its key. */
private fun applied(metadata: Map<String, String>, fields: Map<String, String?>): Map<String, String> {
    val result = LinkedHashMap(metadata)
    for ((key, value) in fields) {
        if (value == null) result.remove(key) else result[key] = value
    }
    return result
}

private fun activeHolders(details: SpaceDetails): Map<RoleId, Set<AccountId>> =
    details.members.filter { it.status == RoomMemberStatus.ACTIVE }
        .flatMap { member -> member.roles.map { it to member.accountId } }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
