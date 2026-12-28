package org.yapyap.gui.prefs

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.yapyap.gui.state.roomOfKey
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry

/** The rail as a device kept it in its preferences before it moved to the account's settings; only read from then on. */
@Serializable
data class OldSpaceRail(val entries: List<Entry> = emptyList()) {
    /** Spaces go by their control room's [org.yapyap.gui.state.roomKey]. */
    @Serializable
    sealed interface Entry {
        @Serializable
        @SerialName("space")
        data class Space(val key: String) : Entry

        @Serializable
        @SerialName("folder")
        data class Folder(
            val id: String,
            val spaces: List<String>,
            val expanded: Boolean = false,
            val name: String? = null,
            val colour: String? = null,
        ) : Entry
    }

    /** The ids of the folders that were open. */
    val openFolders: List<String> get() = entries.filterIsInstance<Entry.Folder>().filter { it.expanded }.map { it.id }

    fun toEntries(): List<SpaceRailEntry> = entries.mapNotNull { entry ->
        when (entry) {
            is Entry.Space -> spaceOf(entry.key)?.let { SpaceRailEntry.Space(it) }
            is Entry.Folder -> SpaceRailEntry.Folder(
                id = entry.id,
                spaces = entry.spaces.mapNotNull(::spaceOf),
                name = entry.name?.take(SpaceRail.MAX_FOLDER_NAME_CHARS),
                colour = entry.colour,
            )
        }
    }

    private fun spaceOf(key: String): SpaceId? = roomOfKey(key)?.let(::SpaceId)
}
