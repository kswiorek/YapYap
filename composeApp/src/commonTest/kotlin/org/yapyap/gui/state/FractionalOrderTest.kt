package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.RoleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class FractionalOrderTest {
    private fun role(key: String?, id: Uuid = Uuid.random()) = SpaceRoleView(
        RoleId(id),
        if (key == null) emptyMap() else mapOf(SpaceMetadataKeys.ORDER to key),
        emptyMap(),
    )

    /** Applies [keys] to [roles] and returns them in the order the keys give. */
    private fun reordered(roles: List<SpaceRoleView>, keys: Map<RoleId, String>): List<SpaceRoleView> =
        roles.map { r -> keys[r.roleId]?.let { r.copy(metadata = r.metadata + (SpaceMetadataKeys.ORDER to it)) } ?: r }
            .sortedWith(SpaceRoles.comparator)

    @Test
    fun between_noNeighbours_givesAValidKey() {
        assertTrue(FractionalOrder.isValid(FractionalOrder.between(null, null)))
    }

    @Test
    fun between_twoKeys_isStrictlyBetweenThem() {
        val pairs = listOf("1" to "2", "1" to "11", "V" to "W", "0V" to "1", "z" to "zz1", "Vz" to "W")

        pairs.forEach { (a, b) ->
            val key = FractionalOrder.between(a, b)
            assertTrue(a < key && key < b, "$key not between $a and $b")
            assertTrue(FractionalOrder.isValid(key))
        }
    }

    @Test
    fun between_repeatedlyBeforeTheFirst_staysStrictlyDescending() {
        var first = FractionalOrder.between(null, null)
        repeat(200) {
            val next = FractionalOrder.between(null, first)
            assertTrue(next < first, "$next not before $first")
            assertTrue(FractionalOrder.isValid(next))
            first = next
        }
    }

    @Test
    fun between_repeatedlyAfterTheLast_staysStrictlyAscending() {
        var last = FractionalOrder.between(null, null)
        repeat(200) {
            val next = FractionalOrder.between(last, null)
            assertTrue(next > last, "$next not after $last")
            assertTrue(FractionalOrder.isValid(next))
            last = next
        }
    }

    @Test
    fun between_repeatedlyBisectingTheSameGap_staysInsideIt() {
        val low = "V"
        var high = "W"
        repeat(200) {
            val mid = FractionalOrder.between(low, high)
            assertTrue(low < mid && mid < high)
            high = mid
        }
    }

    @Test
    fun between_keysOutOfOrder_isRefused() {
        assertFailsWith<IllegalArgumentException> { FractionalOrder.between("2", "1") }
        assertFailsWith<IllegalArgumentException> { FractionalOrder.between("1", "1") }
    }

    @Test
    fun between_malformedKey_isRefused() {
        assertFailsWith<IllegalArgumentException> { FractionalOrder.between("10", null) }
        assertFailsWith<IllegalArgumentException> { FractionalOrder.between(null, "a-b") }
    }

    @Test
    fun isValid_emptyAndTrailingZero_areNotKeys() {
        assertFalse(FractionalOrder.isValid(""))
        assertFalse(FractionalOrder.isValid("10"))
        assertTrue(FractionalOrder.isValid("01"))
    }

    @Test
    fun comparator_sortsByKeyThenByRoleId() {
        val low = Uuid.parse("00000000-0000-0000-0000-000000000001")
        val high = Uuid.parse("00000000-0000-0000-0000-000000000002")
        val a = role("2", high)
        val b = role("2", low)
        val c = role("1")
        val missing = role(null)

        val sorted = listOf(a, b, c, missing).sortedWith(SpaceRoles.comparator)

        assertEquals(listOf(missing, c, b, a), sorted)
    }

    private fun ids(roles: List<SpaceRoleView>) = roles.map { it.roleId }

    @Test
    fun reorder_unchangedOrder_writesNothing() {
        val roles = listOf(role("1"), role("3"), role("5"))

        assertTrue(FractionalOrder.reorder(SpaceRoles.orderKeys(roles), ids(roles)).isEmpty())
    }

    @Test
    fun reorder_singleMove_writesOneKeyBetweenTheNewNeighbours() {
        val roles = listOf(role("1"), role("3"), role("5"), role("7"))
        val target = listOf(roles[1], roles[2], roles[0], roles[3])

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), ids(target))

        assertEquals(setOf(roles[0].roleId), keys.keys)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_swap_writesOneKey() {
        val roles = listOf(role("1"), role("3"), role("5"))
        val target = listOf(roles[1], roles[0], roles[2])

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), ids(target))

        assertEquals(1, keys.size)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_movedToTheTop_sortsAheadOfTheFormerFirst() {
        val roles = listOf(role("1"), role("3"))
        val target = listOf(roles[1], roles[0])

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), ids(target))

        assertEquals(1, keys.size)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_newRoleOnTop_isTheOnlyOneKeyed() {
        val roles = listOf(role("V"), role("W"))
        val created = RoleId(Uuid.random())

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), listOf(created) + ids(roles))

        assertEquals(setOf(created), keys.keys)
        assertTrue(keys.getValue(created) < "V")
        assertTrue(FractionalOrder.isValid(keys.getValue(created)))
    }

    @Test
    fun reorder_severalNewRoles_getIncreasingKeysInTheirGap() {
        val roles = listOf(role("1"), role("5"))
        val first = RoleId(Uuid.random())
        val second = RoleId(Uuid.random())

        val keys = FractionalOrder.reorder(
            SpaceRoles.orderKeys(roles),
            listOf(roles[0].roleId, first, second, roles[1].roleId)
        )

        assertEquals(setOf(first, second), keys.keys)
        assertTrue("1" < keys.getValue(first) && keys.getValue(first) < keys.getValue(second) && keys.getValue(second) < "5")
    }

    @Test
    fun reorder_deletedRole_isIgnored() {
        val roles = listOf(role("1"), role("3"), role("5"))

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), listOf(roles[0].roleId, roles[2].roleId))

        assertTrue(keys.isEmpty())
    }

    @Test
    fun reorder_equalKeys_keepsOneAndRekeysTheOther() {
        val roles = listOf(role("5"), role("5"))

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), ids(roles))

        assertEquals(1, keys.size)
        assertEquals(ids(roles), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_allKeysInvalid_rekeysEveryRoleInTheTargetOrder() {
        val roles = listOf(role(null), role("10"), role(""))
        val target = listOf(roles[2], roles[0], roles[1])

        val keys = FractionalOrder.reorder(SpaceRoles.orderKeys(roles), ids(target))

        assertEquals(ids(roles).toSet(), keys.keys)
        assertEquals(3, keys.values.toSet().size)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }
}
