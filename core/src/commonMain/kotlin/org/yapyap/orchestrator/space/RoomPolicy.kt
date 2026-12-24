package org.yapyap.orchestrator.space

/**
 * What a room's place in the space model decides for the services (docs/modules/spaces/spaces.md §C.1, §C.3): whether it is a
 * space's control room, whether the link rule ties it to a space, and which of those make it a standalone chat or a
 * call room. Read once per question by [SpaceViewReader.policyOf].
 *
 * @property isControlRoom the room is a space's control room, which carries no content.
 * @property isLinked the room belongs to a space by the link rule.
 * @property isStandalone the room is an ordinary chat: not a control room, not linked, and not a space room still
 * arriving (it claims a space whose control room is not committed here yet).
 * @property holdsCalls the room may host a call: a TEXT_CHANNEL, VOICE_CHANNEL or DIRECT room; a linked text channel
 * does not.
 */
internal data class RoomPolicy(
    val isControlRoom: Boolean,
    val isLinked: Boolean,
    val isStandalone: Boolean,
    val holdsCalls: Boolean,
) {
    /** The room belongs to a space, so its membership and admins are the space's to change. */
    val isSpaceRoom: Boolean get() = isControlRoom || isLinked
}
