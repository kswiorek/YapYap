package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.uuid.Uuid

class SpaceOfferPayloadCodecTest {
    private fun id() = MessageId(Uuid.random())

    private fun offer(
        nameHint: String? = "Club",
        extensions: List<WireExtension> = emptyList(),
    ) = SpaceOfferPayload.Offer(
        spaceId = SpaceId(RoomId(Uuid.random())),
        controlParents = listOf(id(), id()),
        roomParents = listOf(
            SpaceOfferPayload.RoomParents(RoomId(Uuid.random()), listOf(id())),
            SpaceOfferPayload.RoomParents(RoomId(Uuid.random()), emptyList()),
        ),
        candidates = listOf(AccountId("alice"), AccountId("bob")),
        nameHint = nameHint,
        unknownExtensions = extensions,
    )

    @Test
    fun offer_roundTrips() {
        val offer = offer()

        assertEquals(offer, SpaceOfferPayload.decode(offer.encode()))
    }

    @Test
    fun offer_withoutNameHintAndLists_roundTrips() {
        val offer = SpaceOfferPayload.Offer(SpaceId(RoomId(Uuid.random())), emptyList(), emptyList(), emptyList(), null)

        assertEquals(offer, SpaceOfferPayload.decode(offer.encode()))
    }

    @Test
    fun offer_unknownExtensions_arePreservedByteForByte() {
        val offer =
            offer(extensions = listOf(WireExtension(7, byteArrayOf(1, 2, 3)), WireExtension(900, byteArrayOf())))

        val decoded = assertIs<SpaceOfferPayload.Offer>(SpaceOfferPayload.decode(offer.encode()))

        assertEquals(offer.unknownExtensions, decoded.unknownExtensions)
        assertContentEquals(offer.encode(), decoded.encode())
    }

    @Test
    fun offer_decodesThroughMessagePayload() {
        val offer = offer()

        assertEquals(offer, MessagePayload.decode(offer.encode()))
        assertEquals(MessagePayloadFamily.SPACE_OFFER, offer.family)
    }

    @Test
    fun offer_contentId_isFreshPerOffer() {
        val a = offer()

        assertNotEquals(a.contentId, offer().contentId)
    }

    @Test
    fun decode_unknownOfferType_isUnknownAndKeepsBytes() {
        val bytes = byteArrayOf(MessagePayloadFamily.SPACE_OFFER.wireValue, 99, 1, 2, 3)

        val decoded = assertIs<SpaceOfferPayload.Unknown>(MessagePayload.decode(bytes))

        assertContentEquals(bytes, decoded.encode())
    }
}
