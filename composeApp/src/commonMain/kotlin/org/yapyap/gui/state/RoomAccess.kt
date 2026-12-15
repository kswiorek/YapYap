package org.yapyap.gui.state

import org.yapyap.protocol.AccessBit

/**
 * What the local account may do in the open room: the composer, reactions and pins follow the room's effective
 * access bits, and an [archived] room reads only. [archived] is the core's effective value (the room's own archive or
 * its space's); [roomAccess] masks the bits by it once, so a space archive bites here before the core's reconciler
 * has written it to each room.
 */
data class RoomAccess(
    val canWrite: Boolean,
    val canReact: Boolean,
    val canPin: Boolean,
    val archived: Boolean,
) {
    companion object {
        val NONE_SELECTED = RoomAccess(canWrite = false, canReact = false, canPin = false, archived = false)
    }
}

fun roomAccess(bits: Set<AccessBit>, archived: Boolean): RoomAccess = RoomAccess(
    canWrite = AccessBit.WRITE in bits && !archived,
    canReact = AccessBit.REACT in bits && !archived,
    canPin = AccessBit.PIN in bits && !archived,
    archived = archived,
)
