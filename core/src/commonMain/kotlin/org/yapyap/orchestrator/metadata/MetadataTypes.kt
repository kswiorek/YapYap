package org.yapyap.orchestrator.metadata

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MediaRef

/**
 * The stored kind of a metadata subject, public only because the generated SQLDelight code references it.
 * Stored by name: adding a value is a schema-visible change.
 */
public enum class MetadataSubjectKind { ACCOUNT, ROOM, SPACE, ROLE }

/** Whose metadata a row set belongs to: an account (GLOBAL scope), a room, a space, or a custom role of a space (the last two scoped to the control room). */
internal sealed interface MetadataSubject {
    val kind: MetadataSubjectKind

    /** The subject's id as stored in `subject_id`. */
    val idString: String

    data class Account(val accountId: AccountId) : MetadataSubject {
        override val kind: MetadataSubjectKind = MetadataSubjectKind.ACCOUNT
        override val idString: String get() = accountId.id
    }

    data class Room(val roomId: RoomId) : MetadataSubject {
        override val kind: MetadataSubjectKind = MetadataSubjectKind.ROOM
        override val idString: String get() = roomId.value.toHexString()
    }

    data class Space(val spaceId: SpaceId) : MetadataSubject {
        override val kind: MetadataSubjectKind = MetadataSubjectKind.SPACE
        override val idString: String get() = spaceId.roomId.value.toHexString()
    }

    data class Role(val roleId: RoleId) : MetadataSubject {
        override val kind: MetadataSubjectKind = MetadataSubjectKind.ROLE
        override val idString: String get() = roleId.value.toHexString()
    }
}

/** One stored media key of a [subject], with the scope room it was written under. */
internal data class StoredMediaRef(
    val subject: MetadataSubject,
    val scopeRoom: RoomId,
    val key: String,
    val ref: MediaRef,
)
