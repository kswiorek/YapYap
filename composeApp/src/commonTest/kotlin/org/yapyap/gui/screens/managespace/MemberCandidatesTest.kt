package org.yapyap.gui.screens.managespace

import org.yapyap.protocol.AccountId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MemberCandidatesTest {
    private val ann = AccountId("ann")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")
    private val names = mapOf(ann to "Ann", bob to "bobby", carol to "Carol")
    private val active = listOf(carol, bob, ann)

    private fun candidates(holders: Set<AccountId>, query: String) =
        roleMemberCandidates(active, holders, query) { names.getValue(it) }

    @Test
    fun roleMemberCandidates_blankQuery_listsEveryNonHolderByName() {
        assertEquals(listOf(ann, bob), candidates(setOf(carol), "  "))
    }

    @Test
    fun roleMemberCandidates_query_matchesAnyCaseAndTrims() {
        assertEquals(listOf(bob), candidates(emptySet(), " BOB "))
        assertEquals(listOf(ann), candidates(emptySet(), "nn"))
    }

    @Test
    fun roleMemberCandidates_holder_isNeverListed() {
        assertTrue(candidates(setOf(bob), "bob").isEmpty())
    }

    @Test
    fun roleMemberCandidates_manyMembers_areNotCapped() {
        val many = (1..30).map { AccountId("m$it") }

        assertEquals(30, roleMemberCandidates(many, emptySet(), "") { it.id }.size)
    }
}
