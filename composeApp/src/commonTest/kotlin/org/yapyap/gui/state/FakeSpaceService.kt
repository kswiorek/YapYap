package org.yapyap.gui.state

import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** A [SpaceService] over settable [spaces] and [offers] that records every call and answers with the outcome set for it. */
class FakeSpaceService(
    spaces: List<SpaceDetails> = emptyList(),
    offers: List<SpaceOfferView> = emptyList(),
) : SpaceService {
    override val spaces = MutableStateFlow(spaces)
    override val offers = MutableStateFlow(offers)
    override val handovers = MutableStateFlow<Set<SpaceId>>(emptySet())
    var acceptOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    var createSpaceResult: CreateResult<SpaceId, SpaceEventRefusal> =
        CreateResult.Created(SpaceId(RoomId(Uuid.random())))
    var createRoomResult: CreateResult<RoomId, SpaceEventRefusal> = CreateResult.Created(RoomId(Uuid.random()))
    val accepted = mutableListOf<Pair<SpaceId, AccountId>>()
    val dismissed = mutableListOf<Pair<SpaceId, AccountId>>()
    val createdSpaces = mutableListOf<String>()
    var metadataOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    val metadataSets = mutableListOf<Map<String, String?>>()
    val createdRooms = mutableListOf<CreatedRoom>()

    class CreatedRoom(val name: String, val type: RoomType, val bits: Set<AccessBit>)

    override suspend fun createSpace(
        name: String,
        invites: Set<AccountId>
    ): CreateResult<SpaceId, SpaceEventRefusal> {
        createdSpaces += name
        return createSpaceResult
    }

    override suspend fun createRoom(
        spaceId: SpaceId,
        name: String,
        type: RoomType,
        defaultRoleBits: Set<AccessBit>,
    ): CreateResult<RoomId, SpaceEventRefusal> {
        createdRooms += CreatedRoom(name, type, defaultRoleBits)
        return createRoomResult
    }

    override suspend fun acceptOffer(spaceId: SpaceId, inviter: AccountId): Outcome<SpaceEventRefusal> {
        accepted += spaceId to inviter
        return acceptOutcome
    }

    override suspend fun dismissOffer(spaceId: SpaceId, inviter: AccountId) {
        dismissed += spaceId to inviter
    }

    var roleOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    var createRoleResult: CreateResult<RoleId, SpaceEventRefusal> = CreateResult.Created(RoleId(Uuid.random()))
    val accessSets = mutableListOf<Triple<RoomId, RoleId, Set<AccessBit>>>()
    val createdRoles = mutableListOf<Map<String, String>>()
    val roleMetadataSets = mutableListOf<Pair<RoleId, Map<String, String?>>>()
    val assigned = mutableListOf<Pair<AccountId, RoleId>>()
    val unassigned = mutableListOf<Pair<AccountId, RoleId>>()
    val deletedRoles = mutableListOf<RoleId>()

    /** The names of the role and space writes in the order they arrived. */
    val calls = mutableListOf<String>()

    /** While set, [setSpaceMetadata] waits for it. */
    var metadataGate: CompletableDeferred<Unit>? = null

    override suspend fun setRoleAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>,
    ): Outcome<SpaceEventRefusal> {
        calls += "access"
        accessSets += Triple(roomId, roleId, bits)
        return roleOutcome
    }

    override suspend fun createRole(
        spaceId: SpaceId,
        fields: Map<String, String>
    ): CreateResult<RoleId, SpaceEventRefusal> {
        calls += "create"
        createdRoles += fields
        return createRoleResult
    }

    override suspend fun setRoleMetadata(
        spaceId: SpaceId,
        roleId: RoleId,
        fields: Map<String, String?>,
    ): Outcome<SpaceEventRefusal> {
        calls += "metadata"
        roleMetadataSets += roleId to fields
        return roleOutcome
    }

    override suspend fun assignRole(
        spaceId: SpaceId,
        target: AccountId,
        roleId: RoleId
    ): Outcome<SpaceEventRefusal> {
        calls += "assign"
        assigned += target to roleId
        return roleOutcome
    }

    override suspend fun unassignRole(
        spaceId: SpaceId,
        target: AccountId,
        roleId: RoleId
    ): Outcome<SpaceEventRefusal> {
        calls += "unassign"
        unassigned += target to roleId
        return roleOutcome
    }

    override suspend fun deleteRole(spaceId: SpaceId, roleId: RoleId): Outcome<SpaceEventRefusal> {
        calls += "delete"
        deletedRoles += roleId
        return roleOutcome
    }

    var roomOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    val roomMetadataSets = mutableListOf<Pair<RoomId, Map<String, String?>>>()
    val roomArchives = mutableListOf<Pair<RoomId, Boolean>>()

    override suspend fun setRoomArchived(
        spaceId: SpaceId,
        roomId: RoomId,
        archived: Boolean
    ): Outcome<SpaceEventRefusal> {
        roomArchives += roomId to archived
        return roomOutcome
    }

    val policies = mutableListOf<JoinPolicy>()

    override suspend fun setJoinPolicy(spaceId: SpaceId, policy: JoinPolicy): Outcome<SpaceEventRefusal> {
        calls += "policy"
        policies += policy
        return policyOutcome
    }

    var policyOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    override suspend fun setSpaceMetadata(
        spaceId: SpaceId,
        fields: Map<String, String?>
    ): Outcome<SpaceEventRefusal> {
        calls += "space"
        metadataSets += fields
        metadataGate?.await()
        return metadataOutcome
    }

    val mediaSets = mutableListOf<Map<String, ProfileImageChange>>()
    var mediaOutcome: Outcome<SpaceEventRefusal> = Outcome.Published

    override suspend fun setSpaceMedia(
        spaceId: SpaceId,
        changes: Map<String, ProfileImageChange>
    ): Outcome<SpaceEventRefusal> {
        calls += "media"
        mediaSets += changes
        return mediaOutcome
    }

    override suspend fun setRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        fields: Map<String, String?>,
    ): Outcome<SpaceEventRefusal> {
        roomMetadataSets += roomId to fields
        return roomOutcome
    }

    /** What each membership call was asked, as "name:account" (or "name"), in order. */
    val memberCalls = mutableListOf<String>()
    var memberOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    val leaves = mutableListOf<AccountId?>()

    override suspend fun archiveSpace(spaceId: SpaceId): Outcome<SpaceEventRefusal> = recorded("archive")
    override suspend fun unarchiveSpace(spaceId: SpaceId): Outcome<SpaceEventRefusal> = recorded("unarchive")

    private fun recorded(call: String, target: AccountId? = null): Outcome<SpaceEventRefusal> {
        memberCalls += if (target == null) call else "$call:${target.id}"
        return memberOutcome
    }

    var inviteOutcome: Outcome<SpaceEventRefusal> = Outcome.Published
    val invited = mutableListOf<AccountId>()
    val shared = mutableListOf<AccountId>()

    override suspend fun invite(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal> {
        invited += target
        return inviteOutcome
    }

    override suspend fun shareOffer(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal> {
        shared += target
        return inviteOutcome
    }

    override suspend fun leave(spaceId: SpaceId, successor: AccountId?): Outcome<SpaceEventRefusal> {
        leaves += successor
        return memberOutcome
    }

    override suspend fun kick(spaceId: SpaceId, target: AccountId) = recorded("kick", target)
    override suspend fun ban(spaceId: SpaceId, target: AccountId) = recorded("ban", target)
    override suspend fun unban(spaceId: SpaceId, target: AccountId) = recorded("unban", target)
    override suspend fun withdrawInvite(spaceId: SpaceId, target: AccountId) = recorded("withdraw", target)
    override suspend fun grantAdmin(spaceId: SpaceId, target: AccountId) = recorded("grantAdmin", target)
    override suspend fun revokeAdmin(spaceId: SpaceId, target: AccountId) = recorded("revokeAdmin", target)
}
