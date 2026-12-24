package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.protocol.AccountId

/** The offers the inbox lists: those from an inviter the local account blocked stay hidden (docs/modules/friends/friends.md §5.3). */
fun offersFromUnblocked(offers: List<SpaceOfferView>, blocked: Set<AccountId>): List<SpaceOfferView> =
    offers.filter { it.inviter !in blocked }
