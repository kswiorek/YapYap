package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.RoomMemberStatus

/** Who an account picker lists before anything is typed: the friends and the other members of the Main list's rooms. */
fun pickerDefaults(relations: Relations, items: List<RoomListItem>, localId: AccountId?): Set<AccountId> {
    val members = listedIn(items, RoomPlacement.MAIN).flatMap { item ->
        item.details.members.filter { it.status == RoomMemberStatus.ACTIVE }.map { it.accountId }
    }
    return (relations.friends + members).filter { it != localId }.toSet()
}

/**
 * What an account picker shows for the typed [query] over the eligible [accounts]: the [defaults], narrowed by the text
 * (a part of the display name); and, whatever the text, an account outside the defaults whose name equals it
 * exactly (all of them, as names are not unique). Only `ACTIVE` accounts, never the local one.
 */
fun pickerCandidates(accounts: List<AccountView>, defaults: Set<AccountId>, query: String): List<AccountView> {
    val eligible = accounts.filter { it.status == IdentityStatus.ACTIVE && !it.isLocal }
    val text = query.trim()
    val listed = eligible.filter { it.accountId in defaults && it.displayName.contains(text, ignoreCase = true) }
    val exact = if (text.isEmpty()) emptyList() else {
        eligible.filter { it.accountId !in defaults && it.displayName.equals(text, ignoreCase = true) }
    }
    return (listed + exact).sortedBy { it.displayName.lowercase() }
}
