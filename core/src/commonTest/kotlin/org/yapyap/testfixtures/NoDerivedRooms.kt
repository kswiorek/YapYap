package org.yapyap.testfixtures

import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.DerivedRoom
import org.yapyap.orchestrator.dag.DerivedRooms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/** A directory that knows no `DIRECT` or `SELF` room: for tests whose rooms are never one. */
internal object NoDerivedRooms : DerivedRooms {
    override suspend fun find(roomId: RoomId): DerivedRoom? = null

    override suspend fun directWith(other: AccountId): DerivedRoom.Direct? = null

    /** The room of an account no test has. */
    override suspend fun self(): DerivedRoom.Self = DerivedRoom.Self.of(DefaultCryptoProvider(), AccountId("nobody"))
}
