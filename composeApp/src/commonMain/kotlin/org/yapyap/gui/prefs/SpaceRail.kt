package org.yapyap.gui.prefs

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.state.roomOfKey
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry as AccountRailEntry

/** One rail position: a space on its own, or a folder of spaces. Spaces are keyed like rooms, by their id's string. */
@Serializable
sealed interface SpaceRailEntry {
    @Serializable
    @SerialName("space")
    data class Space(val key: String) : SpaceRailEntry

    /**
     * At least two spaces: a folder left with one dissolves into it. [name] and [colour] (`#RRGGBB`) are the user's own
     * label and tint; null leaves the rail's defaults. Whether it is [expanded] is this device's own.
     */
    @Serializable
    @SerialName("folder")
    data class Folder(
        val id: String,
        val spaces: List<String>,
        val expanded: Boolean = false,
        val name: String? = null,
        val colour: String? = null,
    ) : SpaceRailEntry
}

/** Where a dragged space lands: before position [index] of the top level ([folderId] null) or of a folder. */
data class RailSlot(val folderId: String?, val index: Int)

/**
 * The user's order of the spaces in the rail, with their folders: the account's own (`AccountSettings.spaceRail`), as
 * this device shows it. Every operation is pure and returns the new rail; a key or folder it does not hold leaves the
 * rail unchanged.
 */
@Serializable
data class SpaceRail(val entries: List<SpaceRailEntry> = emptyList()) {
    /** Every space key in display order, folders expanded in place. */
    val keys: List<String>
        get() = entries.flatMap {
            when (it) {
                is SpaceRailEntry.Space -> listOf(it.key)
                is SpaceRailEntry.Folder -> it.spaces
            }
        }

    val folderIds: List<String> get() = entries.filterIsInstance<SpaceRailEntry.Folder>().map { it.id }

    /** The ids of the folders that are open. */
    val openFolders: List<String>
        get() = entries.filterIsInstance<SpaceRailEntry.Folder>().filter { it.expanded }.map { it.id }

    /** The rail as the account's settings hold it. A folder's texts are cut to what the core takes. */
    fun toAccountRail(): List<AccountRailEntry> = entries.mapNotNull { entry ->
        when (entry) {
            is SpaceRailEntry.Space -> spaceOfKey(entry.key)?.let { AccountRailEntry.Space(it) }
            is SpaceRailEntry.Folder -> AccountRailEntry.Folder(
                id = entry.id,
                spaces = entry.spaces.mapNotNull(::spaceOfKey),
                name = entry.name?.take(MAX_FOLDER_NAME_CHARS),
                colour = entry.colour,
            )
        }
    }

    /** Drops the spaces no longer [present] and appends the new ones in their given order. */
    fun reconcile(present: List<String>): SpaceRail {
        val presentSet = present.toSet()
        val kept = SpaceRail(
            entries.map {
                when (it) {
                    is SpaceRailEntry.Space -> it
                    is SpaceRailEntry.Folder -> it.copy(spaces = it.spaces.filter { key -> key in presentSet })
                }
            }.filter { it !is SpaceRailEntry.Space || it.key in presentSet },
        ).normalized()
        val known = kept.keys.toSet()
        return SpaceRail(kept.entries + present.filter { it !in known }.distinct().map { SpaceRailEntry.Space(it) })
    }

    /**
     * Moves the space [key] to [slot]. The slot's index counts positions of the rail as it is now, the dragged space
     * still in place, so dropping just below itself is no move.
     */
    fun moveSpace(key: String, slot: RailSlot): SpaceRail {
        if (key !in keys) return this
        val folder = slot.folderId?.let { id -> folder(id) ?: return this }
        val index = slot.index - if (containerOf(key) == slot.folderId && positionOf(key) < slot.index) 1 else 0
        val without = remove(key)
        val result = if (folder == null) {
            val at = index.coerceIn(0, without.entries.size)
            SpaceRail(
                without.entries.subList(0, at) + SpaceRailEntry.Space(key) + without.entries.subList(
                    at,
                    without.entries.size
                )
            )
        } else {
            // Removal does not normalize, so the target folder is still there even when the key was one of its two.
            val target = without.folder(folder.id) ?: return this
            val at = index.coerceIn(0, target.spaces.size)
            without.replaceFolder(
                target.copy(
                    spaces = target.spaces.subList(0, at) + key + target.spaces.subList(
                        at,
                        target.spaces.size
                    )
                )
            )
        }
        return result.normalized()
    }

    /** Moves the folder [id] before top-level position [index], counted with the folder still in place. */
    fun moveFolder(id: String, index: Int): SpaceRail {
        val from = entries.indexOfFirst { it is SpaceRailEntry.Folder && it.id == id }
        if (from < 0) return this
        val folder = entries[from]
        val without = entries.filterIndexed { i, _ -> i != from }
        val at = (if (from < index) index - 1 else index).coerceIn(0, without.size)
        return SpaceRail(without.subList(0, at) + folder + without.subList(at, without.size))
    }

    /**
     * Drops the space [dragged] onto the space [target]: into the target's folder when it has one, else both form a new
     * folder [newFolderId] where the target stood.
     */
    fun stack(dragged: String, target: String, newFolderId: String): SpaceRail {
        if (dragged == target || dragged !in keys || target !in keys) return this
        val targetFolder = containerOf(target)
        if (targetFolder != null) {
            val folder = folder(targetFolder) ?: return this
            return moveSpace(dragged, RailSlot(targetFolder, folder.spaces.size))
        }
        val without = remove(dragged)
        val at = without.entries.indexOfFirst { it is SpaceRailEntry.Space && it.key == target }
        val stacked = SpaceRailEntry.Folder(newFolderId, listOf(target, dragged), expanded = false)
        return SpaceRail(without.entries.mapIndexed { i, entry -> if (i == at) stacked else entry }).normalized()
    }

    /** Moves [key] one place earlier among its siblings; unchanged at the top. */
    fun moveSpaceUp(key: String): SpaceRail {
        val folderId = containerOf(key)
        if (folderId == null) {
            val index = entries.indexOfFirst { it is SpaceRailEntry.Space && it.key == key }
            return if (index <= 0) this else moveSpace(key, RailSlot(null, index - 1))
        }
        val index = folder(folderId)?.spaces?.indexOf(key) ?: -1
        return if (index <= 0) this else moveSpace(key, RailSlot(folderId, index - 1))
    }

    /** Moves [key] one place later among its siblings; unchanged at the end. */
    fun moveSpaceDown(key: String): SpaceRail {
        val folderId = containerOf(key)
        if (folderId == null) {
            val index = entries.indexOfFirst { it is SpaceRailEntry.Space && it.key == key }
            return if (index < 0 || index >= entries.lastIndex) this else moveSpace(key, RailSlot(null, index + 2))
        }
        val spaces = folder(folderId)?.spaces ?: return this
        val index = spaces.indexOf(key)
        return if (index < 0 || index >= spaces.lastIndex) this else moveSpace(key, RailSlot(folderId, index + 2))
    }

    /** Moves folder [id] one place earlier among the top-level entries. */
    fun moveFolderUp(id: String): SpaceRail {
        val index = entries.indexOfFirst { it is SpaceRailEntry.Folder && it.id == id }
        return if (index <= 0) this else moveFolder(id, index - 1)
    }

    /** Moves folder [id] one place later among the top-level entries. */
    fun moveFolderDown(id: String): SpaceRail {
        val index = entries.indexOfFirst { it is SpaceRailEntry.Folder && it.id == id }
        return if (index < 0 || index >= entries.lastIndex) this else moveFolder(id, index + 2)
    }

    /** Gives the folder [id] the [name] (blank for none) and [colour] (null for none). */
    fun styleFolder(id: String, name: String?, colour: String?): SpaceRail {
        val folder = folder(id) ?: return this
        return replaceFolder(folder.copy(name = name?.trim()?.ifEmpty { null }, colour = colour))
    }

    /** The folder holding [key], or null when it stands on its own (or is not in the rail). */
    fun containerOf(key: String): String? =
        entries.firstNotNullOfOrNull { entry -> (entry as? SpaceRailEntry.Folder)?.takeIf { key in it.spaces }?.id }

    private fun folder(id: String): SpaceRailEntry.Folder? =
        entries.firstNotNullOfOrNull { entry -> (entry as? SpaceRailEntry.Folder)?.takeIf { it.id == id } }

    /** The position of [key] within its container: the top level or its folder. */
    private fun positionOf(key: String): Int {
        val folderId = containerOf(key) ?: return entries.indexOfFirst { it is SpaceRailEntry.Space && it.key == key }
        return folder(folderId)?.spaces?.indexOf(key) ?: -1
    }

    private fun remove(key: String): SpaceRail = SpaceRail(
        entries.mapNotNull {
            when (it) {
                is SpaceRailEntry.Space -> it.takeIf { space -> space.key != key }
                is SpaceRailEntry.Folder -> it.copy(spaces = it.spaces - key)
            }
        },
    )

    private fun replaceFolder(folder: SpaceRailEntry.Folder): SpaceRail = SpaceRail(
        entries.map { if (it is SpaceRailEntry.Folder && it.id == folder.id) folder else it },
    )

    /** Empty folders vanish and a folder of one becomes that space. */
    private fun normalized(): SpaceRail = SpaceRail(
        entries.mapNotNull {
            when (it) {
                is SpaceRailEntry.Space -> it
                is SpaceRailEntry.Folder -> when (it.spaces.size) {
                    0 -> null
                    1 -> SpaceRailEntry.Space(it.spaces.single())
                    else -> it
                }
            }
        },
    )

    companion object {
        /** The longest name of a folder the app takes; the core's bound is in bytes and wider. */
        const val MAX_FOLDER_NAME_CHARS = 60

        /** The account's rail [entries] with the folders of [openFolders] open. */
        fun of(entries: List<AccountRailEntry>, openFolders: List<String>): SpaceRail = SpaceRail(
            entries.map { entry ->
                when (entry) {
                    is AccountRailEntry.Space -> SpaceRailEntry.Space(roomKey(entry.spaceId.roomId))
                    is AccountRailEntry.Folder -> SpaceRailEntry.Folder(
                        id = entry.id,
                        spaces = entry.spaces.map { roomKey(it.roomId) },
                        expanded = entry.id in openFolders,
                        name = entry.name,
                        colour = entry.colour,
                    )
                }
            },
        )

        private fun spaceOfKey(key: String): SpaceId? = roomOfKey(key)?.let(::SpaceId)
    }
}
