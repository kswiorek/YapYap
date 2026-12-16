package org.yapyap.orchestrator.metadata

import org.yapyap.protocol.envelopes.MetadataEntry

/**
 * The free-text [entries] a node may commit under the network's text budget (decision A2/I3).
 *
 * The display name never takes part: it lives in `display_name` and is bounded by
 * [org.yapyap.protocol.envelopes.MetadataBounds.MAX_NAME_BYTES]. An entry is admitted while the cumulative UTF-8 bytes
 * of keys and values stay within [budgetBytes]; one that would overflow is skipped whole and the
 * iteration continues, so a smaller later entry may still fit. Every device applies the same rule to the
 * same event, so the committed set is network-uniform.
 */
internal fun admitWithinBudget(entries: List<MetadataEntry>, budgetBytes: Int): List<MetadataEntry> {
    var used = 0
    val admitted = ArrayList<MetadataEntry>(entries.size)
    for (entry in entries) {
        val cost = entry.key.encodeToByteArray().size + (entry.value?.encodeToByteArray()?.size ?: 0)
        if (used + cost <= budgetBytes) {
            used += cost
            admitted += entry
        }
    }
    return admitted
}
