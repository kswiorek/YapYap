package org.yapyap.gui.state

import org.yapyap.protocol.AccessBit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessTogglesTest {
    @Test
    fun enabled_seeAlways_otherBitsNeedSee() {
        assertTrue(AccessToggles.enabled(emptySet(), AccessBit.READ))
        assertFalse(AccessToggles.enabled(emptySet(), AccessBit.PIN))
        assertTrue(AccessToggles.enabled(setOf(AccessBit.READ), AccessBit.PIN))
    }

    @Test
    fun toggled_seeOff_clearsEveryBitThatNeedsSee() {
        val bits = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.PIN)

        assertEquals(emptySet<AccessBit>(), AccessToggles.toggled(bits, AccessBit.READ, on = false))
    }

    @Test
    fun toggled_seeOffWhileInheritedSees_keepsBitsThatNeedSee() {
        val bits = setOf(AccessBit.READ, AccessBit.PIN)

        assertEquals(
            setOf(AccessBit.PIN),
            AccessToggles.toggled(bits, AccessBit.READ, on = false, inherited = setOf(AccessBit.READ)),
        )
    }

    @Test
    fun toggled_otherBit_addsAndRemoves() {
        val on = AccessToggles.toggled(setOf(AccessBit.READ), AccessBit.WRITE, on = true)

        assertEquals(setOf(AccessBit.READ, AccessBit.WRITE), on)
        assertEquals(setOf(AccessBit.READ), AccessToggles.toggled(on, AccessBit.WRITE, on = false))
    }
}
