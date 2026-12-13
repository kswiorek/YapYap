package org.yapyap.transport.network

import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The network monitor on a device with a network (the emulator's own). */
class AndroidNetworkMonitorTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun state_onConnectedDevice_isOnline() {
        assertTrue(AndroidNetworkMonitor.of(context).state.value.online)
    }

    @Test
    fun of_calledTwice_returnsTheProcessMonitor() {
        assertSame(AndroidNetworkMonitor.of(context), AndroidNetworkMonitor.of(context))
    }
}
