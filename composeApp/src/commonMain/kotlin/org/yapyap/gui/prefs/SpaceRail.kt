package org.yapyap.gui.prefs

import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry

/** Where a dragged space lands: before position [index] of the top level ([folderId] null) or of a folder. */
data class RailSlot(val folderId: String?, val index: Int)

/**
 * The user's order of the spaces in the rail, with their folders (`AccountSettings.spaceRail`). Every operation is pure
 * and returns the new rail; a space or folder it does not hold leaves the rail unchanged. A folder has at least two
 * spaces: one left with a single space dissolves into it.
 */
data class SpaceRail(val entries: List<SpaceRailEntry> = emptyList()) {
    /** Every space in display order, those of a folder in its place. */
    val spaces: List<SpaceId>
        get() = entries.flatMap {
            when (it) {
                is SpaceRailEntry.Space -> listOf(it.spaceId)
                is SpaceRailEntry.Folder -> it.spaces
            }
        }

    val folderIds: List<String> get() = entries.filterIsInstance<SpaceRailEntry.Folder>().map { it.id }

    /** Drops the spaces no longer [present] and appends the new ones in their given order. */
    fun reconcile(present: List<SpaceId>): SpaceRail {
        val presentSet = present.toSet()
        val kept = SpaceRail(
            entries.map {
                when (it) {
                    is SpaceRailEntry.Space -> it
                    is SpaceRailEntry.Folder -> it.copy(spaces = it.spaces.filter { space -> space in presentSet })
                }
            }.filter { it !is SpaceRailEntry.Space || it.spaceId in presentSet },
        ).normalized()
        val known = kept.spaces.toSet()
        return SpaceRail(kept.entries + present.filter { it !in known }.distinct().map { SpaceRailEntry.Space(it) })
    }

    /**
     * Moves the space [space] to [slot]. The slot's index counts positions of the rail as it is now, the dragged space
     * still in place, so dropping just below itself is no move.
     */
    fun moveSpace(space: SpaceId, slot: RailSlot): SpaceRail {
        if (space !in spaces) return this
        val folder = slot.folderId?.let { id -> folder(id) ?: return this }
        val index = slot.index - if (containerOf(space) == slot.folderId && positionOf(space) < slot.index) 1 else 0
        val without = remove(space)
        val result = if (folder == null) {
            val at = index.coerceIn(0, without.entries.size)
            SpaceRail(
                without.entries.subList(0, at) + SpaceRailEntry.Space(space) + without.entries.subList(
                    at,
                    without.entries.size
                )
            )
        } else {
            // Removal does not normalize, so the target folder is still there even when the space was one of its two.
            val target = without.folder(folder.id) ?: return this
            val at = index.coerceIn(0, target.spaces.size)
            without.replaceFolder(
                target.copy(
                    spaces = target.spaces.subList(0, at) + space + target.spaces.subList(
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
    fun stack(dragged: SpaceId, target: SpaceId, newFolderId: String): SpaceRail {
        if (dragged == target || dragged !in spaces || target !in spaces) return this
        val targetFolder = containerOf(target)
        if (targetFolder != null) {
            val folder = folder(targetFolder) ?: return this
            return moveSpace(dragged, RailSlot(targetFolder, folder.spaces.size))
        }
        val without = remove(dragged)
        val at = without.entries.indexOfFirst { it is SpaceRailEntry.Space && it.spaceId == target }
        val stacked = SpaceRailEntry.Folder(newFolderId, listOf(target, dragged), name = null, colour = null)
        return SpaceRail(without.entries.mapIndexed { i, entry -> if (i == at) stacked else entry }).normalized()
    }

    /** Moves [space] one place earlier among its siblings; unchanged at the top. */
    fun moveSpaceUp(space: SpaceId): SpaceRail {
        val folderId = containerOf(space)
        if (folderId == null) {
            val index = entries.indexOfFirst { it is SpaceRailEntry.Space && it.spaceId == space }
            return if (index <= 0) this else moveSpace(space, RailSlot(null, index - 1))
        }
        val index = folder(folderId)?.spaces?.indexOf(space) ?: -1
        return if (index <= 0) this else moveSpace(space, RailSlot(folderId, index - 1))
    }

    /** Moves [space] one place later among its siblings; unchanged at the end. */
    fun moveSpaceDown(space: SpaceId): SpaceRail {
        val folderId = containerOf(space)
        if (folderId == null) {
            val index = entries.indexOfFirst { it is SpaceRailEntry.Space && it.spaceId == space }
            return if (index < 0 || index >= entries.lastIndex) this else moveSpace(space, RailSlot(null, index + 2))
        }
        val siblings = folder(folderId)?.spaces ?: return this
        val index = siblings.indexOf(space)
        return if (index < 0 || index >= siblings.lastIndex) this else moveSpace(space, RailSlot(folderId, index + 2))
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

    /** Gives the folder [id] the [name] (blank for none, cut to what the app takes) and [colour] (null for none). */
    fun styleFolder(id: String, name: String?, colour: String?): SpaceRail {
        val folder = folder(id) ?: return this
        return replaceFolder(folder.copy(name = name?.trim()?.take(MAX_FOLDER_NAME_CHARS)?.ifEmpty { null }, colour = colour))
    }

    /** The folder holding [space], or null when it stands on its own (or is not in the rail). */
    fun containerOf(space: SpaceId): String? =
        entries.firstNotNullOfOrNull { entry -> (entry as? SpaceRailEntry.Folder)?.takeIf { space in it.spaces }?.id }

    private fun folder(id: String): SpaceRailEntry.Folder? =
        entries.firstNotNullOfOrNull { entry -> (entry as? SpaceRailEntry.Folder)?.takeIf { it.id == id } }

    /** The position of [space] within its container: the top level or its folder. */
    private fun positionOf(space: SpaceId): Int {
        val folderId = containerOf(space) ?: return entries.indexOfFirst { it is SpaceRailEntry.Space && it.spaceId == space }
        return folder(folderId)?.spaces?.indexOf(space) ?: -1
    }

    private fun remove(space: SpaceId): SpaceRail = SpaceRail(
        entries.mapNotNull {
            when (it) {
                is SpaceRailEntry.Space -> it.takeIf { entry -> entry.spaceId != space }
                is SpaceRailEntry.Folder -> it.copy(spaces = it.spaces - space)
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
    }
}
