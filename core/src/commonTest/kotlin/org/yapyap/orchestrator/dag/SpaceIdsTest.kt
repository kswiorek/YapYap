package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.uuid.Uuid

class SpaceIdsTest {
    private val crypto = DefaultCryptoProvider()

    @Test
    fun defaultRoleId_sameSpace_isDeterministic() = runTest {
        val space = SpaceId(RoomId(Uuid.random()))

        assertEquals(SpaceIds.defaultRoleId(crypto, space), SpaceIds.defaultRoleId(crypto, space))
    }

    @Test
    fun defaultRoleId_differentSpaces_differ() = runTest {
        val a = SpaceId(RoomId(Uuid.random()))
        val b = SpaceId(RoomId(Uuid.random()))

        assertNotEquals(SpaceIds.defaultRoleId(crypto, a), SpaceIds.defaultRoleId(crypto, b))
    }
}
