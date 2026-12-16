package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.store.Room
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry

/** What a space's control room says about its linked rooms: their text metadata and display names. */
internal object SpaceRoomMetadata {
    /** The text fields of [entries]; an entry without a value is a cleared key. */
    fun textFields(entries: List<MetadataEntry>): Map<String, String> =
        entries.mapNotNull { entry -> entry.value?.let { entry.key to it } }.toMap()

    /** The text metadata of every subject in [entries] (one `entriesOfKind` read of a space's rooms or roles), by subject. */
    fun fieldsBySubject(entries: Map<MetadataSubject, List<MetadataEntry>>): Map<MetadataSubject, Map<String, String>> =
        entries.mapValues { (_, subjectEntries) -> textFields(subjectEntries) }

    /** The room's display name: the control room's `name`, else the genesis name. */
    fun nameOf(fields: Map<String, String>, room: Room): String = fields[MetadataBounds.NAME_KEY] ?: room.name
}
