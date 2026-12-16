package org.yapyap.gui.state

import androidx.compose.ui.graphics.Color
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomMemberStatus

/** What the GUI makes of a space role's text metadata: name, colour, hoisting and the order of the custom roles. */
object SpaceRoles {
    /** `#RRGGBB`; the role's colour on chips and on the names of its holders. */
    const val COLOUR = "colour"

    /** The fractional key of [FractionalOrder]. */
    const val ORDER = SpaceMetadataKeys.ORDER

    /** `"true"` when the role has its own group in the members panel; the key is removed to unset. */
    const val HOIST = "hoist"

    /** The colours a role can be given, as `#RRGGBB`. */
    val PALETTE: List<String> = listOf(
        "#E74C3C", "#E67E22", "#F1C40F", "#2ECC71", "#1ABC9C",
        "#3498DB", "#6C5CE7", "#E91E63", "#95A5A6", "#8D6E63",
    )

    /** Roles highest first: by key (a missing key sorts first), then by role id. */
    val comparator: Comparator<SpaceRoleView> =
        compareBy<SpaceRoleView> { it.metadata[ORDER].orEmpty() }.thenBy { it.roleId.value.toString() }

    /** The custom roles of [details], highest first; the default role is not among them. */
    fun custom(details: SpaceDetails): List<SpaceRoleView> =
        details.roles.filter { it.roleId != details.defaultRoleId }.sortedWith(comparator)

    /** The `order` key each of [roles] has now, null for none. */
    fun orderKeys(roles: List<SpaceRoleView>): Map<RoleId, String?> =
        roles.associate { it.roleId to it.metadata[ORDER] }

    /** The role's own name, or null when it has none (the GUI then shows a fallback). */
    fun name(role: SpaceRoleView): String? = role.metadata[SpaceMetadataKeys.NAME]?.takeIf { it.isNotBlank() }

    /** The role's colour; null when none is set or the value is not `#RRGGBB`. */
    fun colour(role: SpaceRoleView): Color? = parseColour(role.metadata[COLOUR])

    fun hoisted(role: SpaceRoleView): Boolean = role.metadata[HOIST] == "true"

    /** [roleIds] resolved against [ordered] (the custom roles in order), in that order. */
    fun held(roleIds: Set<RoleId>, ordered: List<SpaceRoleView>): List<SpaceRoleView> =
        ordered.filter { it.roleId in roleIds }

    /** The colour of the highest role of [roleIds] that has one; null when none does. */
    fun nameColour(roleIds: Set<RoleId>, ordered: List<SpaceRoleView>): Color? =
        held(roleIds, ordered).firstNotNullOfOrNull { colour(it) }

    /** The name colour of every `ACTIVE` member of [details] whose roles give one. */
    fun nameColours(details: SpaceDetails): Map<AccountId, Color> {
        val ordered = custom(details)
        return details.members.filter { it.status == RoomMemberStatus.ACTIVE }
            .mapNotNull { member -> nameColour(member.roles, ordered)?.let { member.accountId to it } }
            .toMap()
    }

    /** Parses `#RRGGBB` (any case) into an opaque colour. */
    fun parseColour(hex: String?): Color? {
        if (hex == null || hex.length != 7 || hex[0] != '#') return null
        val digits = hex.substring(1)
        if (!digits.all { it in "0123456789abcdefABCDEF" }) return null
        val rgb = digits.toInt(16)
        return Color(0xFF000000.toInt() or rgb)
    }
}
