package org.yapyap.orchestrator.metadata

import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.hasEntryShapeProblems

/** What an honest writer's text check found wrong with a metadata diff: what the fold would otherwise drop silently. */
internal enum class MetadataTextProblem {
    /** A `name` entry that is blank or over its bounds (or null where removal is not allowed). */
    NAME,

    /** An entry key outside the key pattern, a key given twice, or a null value where removal is not allowed. */
    FIELDS,

    /** The commit would drop a free-text field to stay within the text budget. */
    OVER_BUDGET,
}

/**
 * The honest-client check every metadata writer shares: the name on its own first, then the shape of every entry,
 * then the network's text budget over the fields (the name never counts against it; a null value is a removal and
 * is no field). The fold's own shape check stays authoritative; this only refuses before writing what it would drop.
 */
internal fun metadataTextProblem(
    entries: List<MetadataEntry>,
    allowNullValues: Boolean,
    budgetBytes: Int,
): MetadataTextProblem? {
    val names = entries.filter { it.key == MetadataBounds.NAME_KEY }
    if (names.any { listOf(it).hasEntryShapeProblems(allowNullValues) }) return MetadataTextProblem.NAME
    if (entries.hasEntryShapeProblems(allowNullValues)) return MetadataTextProblem.FIELDS
    val fields = entries.filter { it.key != MetadataBounds.NAME_KEY && it.value != null }
    val admitted = admitWithinBudget(fields, budgetBytes)
    return MetadataTextProblem.OVER_BUDGET.takeIf { admitted.size < fields.size }
}

/** The free-text fields of [entries] a node commits: every entry but the name, within the text budget. */
internal fun admittedFields(entries: List<MetadataEntry>, budgetBytes: Int): List<MetadataEntry> =
    admitWithinBudget(entries.filter { it.key != MetadataBounds.NAME_KEY }, budgetBytes)
