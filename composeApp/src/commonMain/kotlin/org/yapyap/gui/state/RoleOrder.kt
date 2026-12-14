package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.RoleId

/**
 * The order of a space's custom roles, kept in each role's `order` metadata key as a fractional index: a string of
 * base-62 digits read as a fraction, compared lexicographically. A reordering writes fresh keys only to the roles that
 * left the longest run already in order, each strictly between its neighbours'. Roles sort by key, ties and missing
 * keys by role id; the first role is the highest. Keys never end in the zero digit, so a key always exists before and after any other.
 */
object RoleOrder {
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val BASE = 62

    /** Custom roles first to last: by key (a missing key sorts first), then by role id. */
    val comparator: Comparator<SpaceRoleView> =
        compareBy<SpaceRoleView> { it.metadata[SpaceRoles.ORDER].orEmpty() }.thenBy { it.roleId.value.toString() }

    /** Whether [key] can take part in ordering: non-empty digits not ending in the zero digit. */
    fun isValid(key: String): Boolean = key.isNotEmpty() && key.all { it in DIGITS } && key.last() != DIGITS[0]

    /** A key strictly between [before] and [after]; null stands for the start and the end. Both must be valid keys, [before] < [after]. */
    fun between(before: String?, after: String?): String {
        require(before == null || isValid(before)) { "Invalid order key: $before" }
        require(after == null || isValid(after)) { "Invalid order key: $after" }
        require(before == null || after == null || before < after) { "Order keys out of order: $before, $after" }
        return midpoint(before.orEmpty(), after)
    }

    /**
     * The `order` keys to write so the roles of [target] (highest first) sort in that order, as few as possible. [baseline]
     * holds the existing roles with the keys they have now; a role of [target] not in it is new and always gets a key,
     * and a role of [baseline] missing from [target] is ignored. The existing roles on a longest run whose keys are
     * valid and strictly increasing in the target order keep their keys; every other role gets a fresh key between the
     * kept neighbours' (and between each other's, in order).
     */
    fun reorder(baseline: List<SpaceRoleView>, target: List<RoleId>): Map<RoleId, String> {
        val existing = baseline.associate { it.roleId to key(it)?.takeIf { key -> isValid(key) } }
        val keys = target.map { existing[it] }
        val kept = longestIncreasing(keys)
        val written = LinkedHashMap<RoleId, String>()
        var previous: String? = null
        target.forEachIndexed { index, roleId ->
            if (index in kept) {
                previous = keys[index]
            } else {
                val next = (index + 1 until target.size).firstOrNull { it in kept }?.let { keys[it] }
                val fresh = between(previous, next)
                written[roleId] = fresh
                previous = fresh
            }
        }
        return written
    }

    /** The indices of a longest strictly increasing run of [keys], skipping the nulls. */
    private fun longestIncreasing(keys: List<String?>): Set<Int> {
        val length = IntArray(keys.size)
        val before = IntArray(keys.size) { -1 }
        for (i in keys.indices) {
            val key = keys[i] ?: continue
            length[i] = 1
            for (j in 0 until i) {
                val other = keys[j] ?: continue
                if (other < key && length[j] + 1 > length[i]) {
                    length[i] = length[j] + 1
                    before[i] = j
                }
            }
        }
        var end = length.indices.maxByOrNull { length[it] } ?: return emptySet()
        if (length[end] == 0) return emptySet()
        val run = mutableSetOf<Int>()
        while (end >= 0) {
            run += end
            end = before[end]
        }
        return run
    }

    /** A role's raw key, or null when it has none or it is blank. */
    private fun key(role: SpaceRoleView): String? = role.metadata[SpaceRoles.ORDER]?.takeIf { it.isNotEmpty() }

    private fun midpoint(a: String, b: String?): String {
        if (b != null) {
            var common = 0
            while ((a.getOrNull(common) ?: DIGITS[0]) == b[common]) common++
            if (common > 0) return b.substring(0, common) + midpoint(a.drop(common), b.drop(common))
        }
        val low = if (a.isEmpty()) 0 else DIGITS.indexOf(a[0])
        val high = if (b == null) BASE else DIGITS.indexOf(b[0])
        if (high - low > 1) return DIGITS[(low + high + 1) / 2].toString()
        if (b != null && b.length > 1) return b.substring(0, 1)
        return DIGITS[low] + midpoint(a.drop(1), null)
    }
}
