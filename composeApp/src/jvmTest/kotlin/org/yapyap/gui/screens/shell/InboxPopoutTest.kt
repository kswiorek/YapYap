package org.yapyap.gui.screens.shell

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
}
