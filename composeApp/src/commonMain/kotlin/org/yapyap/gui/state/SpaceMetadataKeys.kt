package org.yapyap.gui.state

/** The text metadata keys the GUI reads and writes on spaces and on their roles; the core's own constants are internal. */
object SpaceMetadataKeys {
    const val NAME = "name"
    const val DESCRIPTION = "description"

    /** A room's category name. */
    const val CATEGORY = "category"

    /** The [FractionalOrder] key of a role or of a room. */
    const val ORDER = "order"

    /** `#RRGGBB`; a role's colour on chips and on the names of its holders. */
    const val COLOUR = "colour"

    /** `"true"` when a role has its own group in the members panel; the key is removed to unset. */
    const val HOIST = "hoist"
}
