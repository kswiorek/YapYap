package org.yapyap.gui.state

import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.group
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class AccountPickingTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")
    private val dave = AccountId("dave")
    private val accounts = listOf(
        account(me, "Me", local = true),
        account(alice, "Alice"),
        account(bob, "Bob"),
        account(carol, "Carol"),
        account(dave, "Alice"),
    )

    private fun names(list: List<org.yapyap.orchestrator.runtime.identity.AccountView>) = list.map { it.accountId.id }

    @Test
    fun pickerDefaults_friendsAndMembersOfMainRoomsOnly() {
        val relations = Relations.EMPTY.copy(friends = setOf(alice))
        val items = listOf(
            item(group(bob, own = true)),
            item(group(carol), RoomPlacement.OTHERS),
        )
        assertEquals(setOf(alice, bob), pickerDefaults(relations, items, me))
    }

    @Test
    fun pickerDefaults_neverTheLocalAccountNorRemovedMembers() {
        val items = listOf(item(group(bob, carol, own = true, removed = setOf(carol))))
        assertEquals(setOf(bob), pickerDefaults(Relations.EMPTY.copy(friends = setOf(me)), items, me))
    }

    @Test
    fun pickerCandidates_blankQuery_listsTheDefaultsOnly() {
        assertEquals(listOf("alice", "bob"), names(pickerCandidates(accounts, setOf(alice, bob), "")))
    }

    @Test
    fun pickerCandidates_typedText_narrowsTheDefaults() {
        assertEquals(listOf("bob"), names(pickerCandidates(accounts, setOf(alice, bob), "bo")))
    }

    @Test
    fun pickerCandidates_partialNameOutsideTheDefaults_isNotOffered() {
        assertEquals(emptyList(), names(pickerCandidates(accounts, setOf(bob), "caro")))
    }

    @Test
    fun pickerCandidates_exactNameOutsideTheDefaults_appearsForEveryMatch() {
        assertEquals(listOf("alice", "dave"), names(pickerCandidates(accounts, emptySet(), " alice ")))
    }

    @Test
    fun pickerCandidates_exactNameAndDefaultMatch_listEachOnce() {
        assertEquals(listOf("alice", "dave"), names(pickerCandidates(accounts, setOf(alice), "Alice")))
    }

    @Test
    fun pickerCandidates_onlyActiveAccountsNeverTheLocalOne() {
        val withBanned = accounts + account(AccountId("eve"), "Eve", status = IdentityStatus.BANNED)
        val defaults = setOf(me, alice, AccountId("eve"))
        assertEquals(listOf("alice"), names(pickerCandidates(withBanned, defaults, "")))
        assertEquals(emptyList(), names(pickerCandidates(withBanned, defaults, "eve")))
        assertEquals(emptyList(), names(pickerCandidates(withBanned, defaults, "Me")))
    }
}
