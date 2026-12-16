package org.yapyap.gui.state

import org.yapyap.protocol.AccessBit

/** The See rule on one role's bits in a room: the bits that need [AccessBit.READ] work only while it is held. */
object AccessToggles {
    /** Whether the switch of [bit] can be used given the [seen] bits in force; See always can, the rest need See. */
    fun enabled(seen: Set<AccessBit>, bit: AccessBit): Boolean = bit == AccessBit.READ || AccessBit.READ in seen

    /** [bits] with [bit] switched [on] or off, then [settled]. */
    fun toggled(
        bits: Set<AccessBit>,
        bit: AccessBit,
        on: Boolean,
        inherited: Set<AccessBit> = emptySet()
    ): Set<AccessBit> =
        settled(if (on) bits + bit else bits - bit, inherited)

    /** [bits] without the bits that need See when neither [bits] nor the [inherited] bits of the default role hold it. */
    fun settled(bits: Set<AccessBit>, inherited: Set<AccessBit> = emptySet()): Set<AccessBit> =
        if (AccessBit.READ in bits || AccessBit.READ in inherited) bits else bits - AccessBit.GRANTABLE
}
