package org.yapyap.gui.state

import org.yapyap.gui.state.RoomFixtures.dm
import org.yapyap.gui.state.RoomFixtures.group
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DuplicateConversationTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")

    private fun previewAt(millis: Long) = Instant.fromEpochMilliseconds(millis).let { at ->
        RoomPreview(
            MessageId(Uuid.random()), alice, at,
            MessageDisplayItem.Text(MessageId(Uuid.random()), alice, at, "hi", emptyList()),
        )
    }

    @Test
    fun existingConversation_singleAccountWithDmContent_isTheDm() {
        val dm = item(dm(alice, own = true))
        val group = item(group(alice, own = true))
        assertEquals(dm.details.roomId, existingConversation(listOf(group, dm), me, setOf(alice)))
    }

    @Test
    fun existingConversation_singleAccountDmWithoutContent_isNotAConversation() {
        assertNull(existingConversation(listOf(item(dm(alice))), me, setOf(alice)))
    }

    @Test
    fun existingConversation_singleAccountWithoutDmContent_fallsBackToAGroupOfThePair() {
        val pair = item(group(alice, own = true))
        assertEquals(pair.details.roomId, existingConversation(listOf(item(dm(alice)), pair), me, setOf(alice)))
    }

    @Test
    fun existingConversation_exactActiveMemberSet_matchesTheMostRecentRoom() {
        val old = item(group(alice, bob, own = true), preview = previewAt(100))
        val recent = item(group(alice, bob, own = true), preview = previewAt(300))
        val silent = item(group(alice, bob, own = true))
        assertEquals(recent.details.roomId, existingConversation(listOf(old, silent, recent), me, setOf(alice, bob)))
    }

    @Test
    fun existingConversation_supersetOrSubsetOfMembers_doesNotMatch() {
        val rooms = listOf(item(group(alice, bob, carol, own = true)), item(group(alice, own = true)))
        assertNull(existingConversation(rooms, me, setOf(alice, bob)))
    }

    @Test
    fun existingConversation_removedMembersDoNotCount() {
        val room = item(group(alice, bob, carol, own = true, removed = setOf(carol)))
        assertEquals(room.details.roomId, existingConversation(listOf(room), me, setOf(alice, bob)))
    }

    @Test
    fun existingConversation_roomOfASpaceAndTheDmOfAnotherAccount_areIgnored() {
        val inSpace = item(group(alice, spaceId = SpaceId(RoomId(Uuid.random()))))
        val other = item(dm(bob, own = true))
        assertNull(existingConversation(listOf(inSpace, other), me, setOf(alice)))
    }

    @Test
    fun existingConversation_noMembersOrNoLocalAccount_isNull() {
        val room = item(group(alice, own = true))
        assertNull(existingConversation(listOf(room), me, emptySet()))
        assertNull(existingConversation(listOf(room), null, setOf(alice)))
    }
}
