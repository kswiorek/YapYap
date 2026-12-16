package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId

/**
 * One role as the manage dialog edits it. [name] is the raw text of the field; [access] has an entry only for the
 * rooms the role holds bits on; [holders] are the `ACTIVE` members holding the role (always empty for the default role).
 */
data class RoleDraft(
    val roleId: RoleId,
    val name: String,
    val colour: String?,
    val hoisted: Boolean,
    val access: Map<RoomId, Set<AccessBit>>,
    val holders: Set<AccountId>,
) {
    fun bits(roomId: RoomId): Set<AccessBit> = access[roomId].orEmpty()

    fun sees(roomId: RoomId): Boolean = AccessBit.READ in bits(roomId)
}

/** A role to create; [roleId] is the draft's temporary id, [fields] its metadata (name, colour, hoist, order). */
data class RoleCreation(val roleId: RoleId, val fields: Map<String, String>)

/** The metadata keys of an existing role that changed; a null value removes the key. */
data class RoleUpdate(val roleId: RoleId, val fields: Map<String, String?>)

/** The bits [roleId] is to hold on [roomId]; [roleId] is a temporary id while the role is still to be created. */
data class AccessChange(val roleId: RoleId, val roomId: RoomId, val bits: Set<AccessBit>)

/** [accountId] is to start or stop holding [roleId]; [roleId] is a temporary id while the role is still to be created. */
data class RoleHolding(val roleId: RoleId, val accountId: AccountId)

/**
 * What saving a [SpaceDraft] writes, each list in the order of the calls: the space's own metadata, its join policy, its pictures, then the roles to
 * create, their metadata updates, access changes, assignments and removals, and the roles to delete.
 */
data class SpaceDiff(
    val space: Map<String, String?>,
    /** The join policy to set; null when it stays. */
    val joinPolicy: JoinPolicy?,
    /** The pictures to replace or remove, by media key; a picture to keep is not listed. */
    val media: Map<String, ProfileImageChange>,
    val created: List<RoleCreation>,
    val updated: List<RoleUpdate>,
    val access: List<AccessChange>,
    val assigned: List<RoleHolding>,
    val unassigned: List<RoleHolding>,
    val deleted: List<RoleId>,
) {
    val isEmpty: Boolean
        get() = space.isEmpty() && joinPolicy == null && media.isEmpty() && created.isEmpty() && updated.isEmpty() && access.isEmpty() &&
                assigned.isEmpty() && unassigned.isEmpty() && deleted.isEmpty()
}
