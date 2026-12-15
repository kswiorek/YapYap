package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.Room
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry

/** What a space's control room says about its linked rooms: their text metadata and display names. */
internal object SpaceRoomMetadata {
    /** The text fields of [entries]; an entry without a value is a cleared key. */
    fun textFields(entries: List<MetadataEntry>): Map<String, String> =
        entries.mapNotNull { entry -> entry.value?.let { entry.key to it } }.toMap()

    /** The text metadata the control room of [spaceId] set on [room] (category, ordering, name, ...). */
    suspend fun of(metadata: MetadataReader, spaceId: SpaceId, room: Room): Map<String, String> =
        textFields(metadata.entriesOf(MetadataSubject.Room(room.roomId), spaceId.roomId))

    /** The room's display name: the control room's `name`, else the genesis name. */
    fun nameOf(fields: Map<String, String>, room: Room): String = fields[MetadataBounds.NAME_KEY] ?: room.name
}
