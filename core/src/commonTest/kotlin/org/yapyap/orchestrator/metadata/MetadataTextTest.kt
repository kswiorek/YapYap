package org.yapyap.orchestrator.metadata

import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MetadataTextTest {

    private fun name(value: String?) = MetadataEntry(MetadataBounds.NAME_KEY, value)

    @Test
    fun metadataTextProblem_blankName_isName() {
        assertEquals(MetadataTextProblem.NAME, metadataTextProblem(listOf(name(" ")), allowNullValues = true, 100))
    }

    @Test
    fun metadataTextProblem_nullNameWhereRemovalIsAllowed_isAccepted() {
        assertNull(metadataTextProblem(listOf(name(null)), allowNullValues = true, 100))
    }

    @Test
    fun metadataTextProblem_nullNameWhereRemovalIsNotAllowed_isName() {
        assertEquals(MetadataTextProblem.NAME, metadataTextProblem(listOf(name(null)), allowNullValues = false, 100))
    }

    @Test
    fun metadataTextProblem_duplicateKey_isFields() {
        val entries = listOf(MetadataEntry("a", "1"), MetadataEntry("a", "2"))

        assertEquals(MetadataTextProblem.FIELDS, metadataTextProblem(entries, allowNullValues = true, 100))
    }

    @Test
    fun metadataTextProblem_nullFieldWhereRemovalIsNotAllowed_isFields() {
        assertEquals(
            MetadataTextProblem.FIELDS,
            metadataTextProblem(listOf(MetadataEntry("a", null)), allowNullValues = false, 100),
        )
    }

    @Test
    fun metadataTextProblem_fieldsOverBudget_isOverBudgetAndTheNameDoesNotCount() {
        val entries = listOf(name("n".repeat(40)), MetadataEntry("a", "b".repeat(8)))

        assertNull(metadataTextProblem(entries, allowNullValues = false, 9))
        assertEquals(MetadataTextProblem.OVER_BUDGET, metadataTextProblem(entries, allowNullValues = false, 8))
    }

    @Test
    fun metadataTextProblem_removalsDoNotCountAgainstTheBudget() {
        assertNull(metadataTextProblem(listOf(MetadataEntry("a", null)), allowNullValues = true, 0))
    }

    @Test
    fun admittedFields_dropsTheNameAndTheOverflow() {
        val entries = listOf(name("n"), MetadataEntry("big", "x".repeat(50)), MetadataEntry("s", "y"))

        assertEquals(listOf(MetadataEntry("s", "y")), admittedFields(entries, 10))
    }
}
