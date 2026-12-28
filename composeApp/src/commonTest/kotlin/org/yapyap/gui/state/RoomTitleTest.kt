package org.yapyap.gui.state

import org.yapyap.gui.state.RoomFixtures.dm
import org.yapyap.gui.state.RoomFixtures.group
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.protocol.AccountId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomTitleTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val names = mapOf(alice to "Alice", bob to "Bob", me to "Me")

    @Test
    fun roomTitle_dm_isTheOtherName() {
        assertEquals("Alice", roomTitle(dm(alice), names, me, "Notes"))
    }

    @Test
    fun roomTitle_unnamedGroup_isMemberNames() {
        assertEquals("Alice, Bob", roomTitle(group(bob, alice), names, me, "Notes"))
    }

    @Test
    fun memberTitled_onlyForAnUnnamedGroup() {
        assertTrue(item(group(alice, bob)).memberTitled)
        assertFalse(item(group(alice, bob, name = "Plans")).memberTitled)
        assertFalse(item(dm(alice)).memberTitled)
    }

    @Test
    fun roomTitle_namedGroup_isItsName() {
        assertEquals("Plans", roomTitle(group(alice, bob, name = "Plans"), names, me, "Notes"))
    }

    @Test
    fun roomTitle_unnamedGroupWithNoKnownNames_isBlank() {
        assertEquals("", roomTitle(group(AccountId("stranger")), names, me, "Notes"))
    }
}
