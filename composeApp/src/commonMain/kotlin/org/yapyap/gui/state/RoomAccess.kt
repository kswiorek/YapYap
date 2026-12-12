package org.yapyap.gui.state

import org.yapyap.protocol.AccessBit

/**
 * What the local account may do in the open room: the composer, reactions and pins follow the room's effective
 * access bits, and an [archived] room (its own archive or its space's) reads only.
 */
data class RoomAccess(
    val canWrite: Boolean,
    val canReact: Boolean,
    val canPin: Boolean,
    val archived: Boolean,
) {
    companion object {
        val READ_ONLY = RoomAccess(canWrite = false, canReact = false, canPin = false, archived = false)
    }
}

fun roomAccess(bits: Set<AccessBit>, archived: Boolean): RoomAccess = RoomAccess(
    canWrite = AccessBit.WRITE in bits && !archived,
    canReact = AccessBit.REACT in bits && !archived,
    canPin = AccessBit.PIN in bits && !archived,
    archived = archived,
)
