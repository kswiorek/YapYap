package org.yapyap.gui.screens.managespace

import org.yapyap.protocol.AccountId

/**
 * The members of [active] that may still be given a role: those not in [holders] whose name ([nameOf]) contains the
 * trimmed [query] (any case; everyone when it is blank), sorted by name.
 */
internal fun roleMemberCandidates(
    active: List<AccountId>,
    holders: Set<AccountId>,
    query: String,
    nameOf: (AccountId) -> String,
): List<AccountId> {
    val needle = query.trim()
    return active.filter { it !in holders && nameOf(it).contains(needle, ignoreCase = true) }
        .sortedBy { nameOf(it).lowercase() }
}
