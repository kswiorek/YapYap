package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.RoomFixtures
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

class InboxPopoutTest {
    private fun offer(joining: Boolean) = SpaceOfferView(
        SpaceId(RoomId(Uuid.random())),
        AccountId("alice"),
        "Club",
        Instant.fromEpochMilliseconds(0),
        joining,
    )

    @Test
    fun pendingInvitationCount_skipsOffersAlreadyJoining() {
        assertEquals(2, pendingInvitationCount(listOf(offer(false), offer(true), offer(false))))
    }

    @Test
    fun pendingInvitationCount_noOffers_isZero() {
        assertEquals(0, pendingInvitationCount(emptyList()))
    }

    private fun mentioning(placement: RoomPlacement = RoomPlacement.MAIN, muted: Boolean = false) =
        RoomFixtures.item(RoomFixtures.group(AccountId("bob")), placement).copy(mentions = 1, muted = muted)

    @Test
    fun inboxBadgeCount_addsAudibleMentionRoomsToPendingOffers() {
        val rooms = listOf(
            mentioning(),
            mentioning(muted = true),
            mentioning(RoomPlacement.OTHERS),
            RoomFixtures.item(RoomFixtures.group(AccountId("carol"))).copy(unread = true),
        )
        assertEquals(2, inboxBadgeCount(listOf(offer(false), offer(true)), rooms, withMentions = true))
        assertEquals(1, inboxBadgeCount(listOf(offer(false), offer(true)), rooms, withMentions = false))
    }
}
