package org.yapyap.protocol

/** One position of the user's order of their spaces: a space on its own, or a folder of spaces. */
public sealed interface SpaceRailEntry {
    public data class Space(val spaceId: SpaceId) : SpaceRailEntry

    /** [id] tells folders apart. [name] and [colour] (`#RRGGBB`) are the user's own; null leaves the defaults. */
    public data class Folder(
        val id: String,
        val spaces: List<SpaceId>,
        val name: String?,
        val colour: String?,
    ) : SpaceRailEntry
}
