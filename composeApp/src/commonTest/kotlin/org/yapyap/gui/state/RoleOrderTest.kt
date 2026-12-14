package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.RoleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class RoleOrderTest {
    private fun role(key: String?, id: Uuid = Uuid.random()) = SpaceRoleView(
        RoleId(id),
        if (key == null) emptyMap() else mapOf(SpaceRoles.ORDER to key),
        emptyMap(),
    )

    /** Applies [keys] to [roles] and returns them in the order the keys give. */
    private fun reordered(roles: List<SpaceRoleView>, keys: Map<RoleId, String>): List<SpaceRoleView> =
        roles.map { r -> keys[r.roleId]?.let { r.copy(metadata = r.metadata + (SpaceRoles.ORDER to it)) } ?: r }
            .sortedWith(RoleOrder.comparator)

    @Test
    fun between_noNeighbours_givesAValidKey() {
        assertTrue(RoleOrder.isValid(RoleOrder.between(null, null)))
    }

    @Test
    fun between_twoKeys_isStrictlyBetweenThem() {
        val pairs = listOf("1" to "2", "1" to "11", "V" to "W", "0V" to "1", "z" to "zz1", "Vz" to "W")

        pairs.forEach { (a, b) ->
            val key = RoleOrder.between(a, b)
            assertTrue(a < key && key < b, "$key not between $a and $b")
            assertTrue(RoleOrder.isValid(key))
        }
    }

    @Test
    fun between_repeatedlyBeforeTheFirst_staysStrictlyDescending() {
        var first = RoleOrder.between(null, null)
        repeat(200) {
            val next = RoleOrder.between(null, first)
            assertTrue(next < first, "$next not before $first")
            assertTrue(RoleOrder.isValid(next))
            first = next
        }
    }

    @Test
    fun between_repeatedlyAfterTheLast_staysStrictlyAscending() {
        var last = RoleOrder.between(null, null)
        repeat(200) {
            val next = RoleOrder.between(last, null)
            assertTrue(next > last, "$next not after $last")
            assertTrue(RoleOrder.isValid(next))
            last = next
        }
    }

    @Test
    fun between_repeatedlyBisectingTheSameGap_staysInsideIt() {
        val low = "V"
        var high = "W"
        repeat(200) {
            val mid = RoleOrder.between(low, high)
            assertTrue(low < mid && mid < high)
            high = mid
        }
    }

    @Test
    fun between_keysOutOfOrder_isRefused() {
        assertFailsWith<IllegalArgumentException> { RoleOrder.between("2", "1") }
        assertFailsWith<IllegalArgumentException> { RoleOrder.between("1", "1") }
    }

    @Test
    fun between_malformedKey_isRefused() {
        assertFailsWith<IllegalArgumentException> { RoleOrder.between("10", null) }
        assertFailsWith<IllegalArgumentException> { RoleOrder.between(null, "a-b") }
    }

    @Test
    fun isValid_emptyAndTrailingZero_areNotKeys() {
        assertFalse(RoleOrder.isValid(""))
        assertFalse(RoleOrder.isValid("10"))
        assertTrue(RoleOrder.isValid("01"))
    }

    @Test
    fun comparator_sortsByKeyThenByRoleId() {
        val low = Uuid.parse("00000000-0000-0000-0000-000000000001")
        val high = Uuid.parse("00000000-0000-0000-0000-000000000002")
        val a = role("2", high)
        val b = role("2", low)
        val c = role("1")
        val missing = role(null)

        val sorted = listOf(a, b, c, missing).sortedWith(RoleOrder.comparator)

        assertEquals(listOf(missing, c, b, a), sorted)
    }

    private fun ids(roles: List<SpaceRoleView>) = roles.map { it.roleId }

    @Test
    fun reorder_unchangedOrder_writesNothing() {
        val roles = listOf(role("1"), role("3"), role("5"))

        assertTrue(RoleOrder.reorder(roles, ids(roles)).isEmpty())
    }

    @Test
    fun reorder_singleMove_writesOneKeyBetweenTheNewNeighbours() {
        val roles = listOf(role("1"), role("3"), role("5"), role("7"))
        val target = listOf(roles[1], roles[2], roles[0], roles[3])

        val keys = RoleOrder.reorder(roles, ids(target))

        assertEquals(setOf(roles[0].roleId), keys.keys)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_swap_writesOneKey() {
        val roles = listOf(role("1"), role("3"), role("5"))
        val target = listOf(roles[1], roles[0], roles[2])

        val keys = RoleOrder.reorder(roles, ids(target))

        assertEquals(1, keys.size)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_movedToTheTop_sortsAheadOfTheFormerFirst() {
        val roles = listOf(role("1"), role("3"))
        val target = listOf(roles[1], roles[0])

        val keys = RoleOrder.reorder(roles, ids(target))

        assertEquals(1, keys.size)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_newRoleOnTop_isTheOnlyOneKeyed() {
        val roles = listOf(role("V"), role("W"))
        val created = RoleId(Uuid.random())

        val keys = RoleOrder.reorder(roles, listOf(created) + ids(roles))

        assertEquals(setOf(created), keys.keys)
        assertTrue(keys.getValue(created) < "V")
        assertTrue(RoleOrder.isValid(keys.getValue(created)))
    }

    @Test
    fun reorder_severalNewRoles_getIncreasingKeysInTheirGap() {
        val roles = listOf(role("1"), role("5"))
        val first = RoleId(Uuid.random())
        val second = RoleId(Uuid.random())

        val keys = RoleOrder.reorder(roles, listOf(roles[0].roleId, first, second, roles[1].roleId))

        assertEquals(setOf(first, second), keys.keys)
        assertTrue("1" < keys.getValue(first) && keys.getValue(first) < keys.getValue(second) && keys.getValue(second) < "5")
    }

    @Test
    fun reorder_deletedRole_isIgnored() {
        val roles = listOf(role("1"), role("3"), role("5"))

        val keys = RoleOrder.reorder(roles, listOf(roles[0].roleId, roles[2].roleId))

        assertTrue(keys.isEmpty())
    }

    @Test
    fun reorder_equalKeys_keepsOneAndRekeysTheOther() {
        val roles = listOf(role("5"), role("5"))

        val keys = RoleOrder.reorder(roles, ids(roles))

        assertEquals(1, keys.size)
        assertEquals(ids(roles), ids(reordered(roles, keys)))
    }

    @Test
    fun reorder_allKeysInvalid_rekeysEveryRoleInTheTargetOrder() {
        val roles = listOf(role(null), role("10"), role(""))
        val target = listOf(roles[2], roles[0], roles[1])

        val keys = RoleOrder.reorder(roles, ids(target))

        assertEquals(ids(roles).toSet(), keys.keys)
        assertEquals(3, keys.values.toSet().size)
        assertEquals(ids(target), ids(reordered(roles, keys)))
    }
}
