package org.yapyap.gui.identity

import org.yapyap.protocol.PeerId

/**
 * Deterministic human-readable device names: curated adjective
 * × noun lists, indices derived from SHA-256 of [PeerId.id]. Display-only sugar;
 * identity stays [org.yapyap.orchestrator.runtime.identity.DeviceView].
 *
 * The lists are fixed constants pinned by golden tests — never silently change them.
 */
object DeviceNames {
    // 64 common adjectives — curated for familiarity, no ambiguous spellings.
    val adjectives: List<String> = listOf(
        "Amber", "Ashen", "Azure", "Bold", "Brass", "Brave", "Bright",
        "Bronze", "Calm", "Cinder", "Clear", "Cobalt", "Copper", "Coral",
        "Crimson", "Dapper", "Dawn", "Dusky", "Eager", "Ember", "Fable",
        "Fern", "Flint", "Frost", "Gentle", "Glacier", "Golden", "Granite",
        "Grove", "Harbor", "Hazel", "Hearty", "Honey", "Iron", "Ivory",
        "Jade", "Jolly", "Juniper", "Keen", "Kind", "Lively", "Lunar",
        "Marble", "Meadow", "Misty", "Nimble", "Noble", "Onyx", "Opal",
        "Peppy", "Pine", "Placid", "Quartz", "Quiet", "Redwood", "River",
        "Sable", "Sage", "Silent", "Solar", "Spruce", "Steady", "Swift", "Tawny",
    )

    // 64 familiar nouns.
    val nouns: List<String> = listOf(
        "Albatross", "Anchor", "Badger", "Beacon", "Beaver", "Birch", "Bison", "Bluff",
        "Brook", "Cabin", "Canyon", "Cliff", "Comet", "Cove", "Crane", "Dale",
        "Dune", "Eagle", "Falcon", "Fern", "Fjord", "Fox", "Gable", "Glade",
        "Grove", "Harbor", "Hawk", "Heath", "Heron", "Hollow", "Hound", "Inlet",
        "Island", "Jackal", "Kestrel", "Lagoon", "Lark", "Linden", "Lynx", "Maple",
        "Marsh", "Meadow", "Mesa", "Moose", "North", "Otter", "Owl", "Pine",
        "Plover", "Quail", "Raven", "Reef", "Ridge", "Robin", "Sparrow", "Summit",
        "Thrush", "Timber", "Trout", "Valley", "Vole", "Willow", "Wren", "Yew",
    )

    init {
        require(adjectives.size == 64 && nouns.size == 64) {
            "DeviceNames lists must stay at 64 entries each (golden-tested)"
        }
    }

    /** Stable display name for a device, e.g. "Amber Falcon". */
    fun from(peerId: PeerId): String {
        val digest = sha256Hex(peerId.id.lowercase())
        // First two bytes → indices. Deterministic across runs and platforms.
        val a = digestByte(digest, 0) % adjectives.size
        val b = digestByte(digest, 1) % nouns.size
        return "${adjectives[a]} ${nouns[b]}"
    }

    private fun digestByte(hex: String, index: Int): Int =
        hex.substring(index * 2, index * 2 + 2).toInt(16)
}
