package org.yapyap.orchestrator.dag

import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.SpaceId

/** Ids derived from a space alone, so every device computes the same one without an event naming it. */
internal object SpaceIds {

    /** The role every member holds in [spaceId]: a hash of a fixed label and the space's control room id. */
    suspend fun defaultRoleId(crypto: CryptoProvider, spaceId: SpaceId): RoleId =
        RoleId(crypto.hashedUuid("YapYapDefaultRoleV1".encodeToByteArray() + spaceId.roomId.value.toByteArray()))
}
