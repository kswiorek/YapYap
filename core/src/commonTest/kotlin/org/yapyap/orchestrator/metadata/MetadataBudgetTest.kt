package org.yapyap.orchestrator.metadata

import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.test.Test
import kotlin.test.assertEquals

class MetadataBudgetTest {

    @Test
    fun admitWithinBudget_allFit_keepsWireOrder() {
        val entries = listOf(MetadataEntry("a", "1"), MetadataEntry("b", "2"))

        assertEquals(entries, admitWithinBudget(entries, 100))
    }

    @Test
    fun admitWithinBudget_overflowingEntry_isSkippedWholeAndLaterSmallerOneFits() {
        val big = MetadataEntry("big", "x".repeat(50))
        val small = MetadataEntry("s", "y")

        assertEquals(listOf(small), admitWithinBudget(listOf(big, small), 10))
    }

    @Test
    fun admitWithinBudget_exactBudget_admitsTheEntry() {
        val entry = MetadataEntry("ab", "cd")

        assertEquals(listOf(entry), admitWithinBudget(listOf(entry), 4))
    }

    @Test
    fun admitWithinBudget_countsUtf8Bytes() {
        val entry = MetadataEntry("k", "éé")

        assertEquals(emptyList(), admitWithinBudget(listOf(entry), 4))
        assertEquals(listOf(entry), admitWithinBudget(listOf(entry), 5))
    }
}
