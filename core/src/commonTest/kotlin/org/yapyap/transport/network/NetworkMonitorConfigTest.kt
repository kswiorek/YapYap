package org.yapyap.transport.network

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

class NetworkMonitorConfigTest {

    @Test
    fun init_wakeGapNotAboveThePollInterval_isRefused() {
        assertFailsWith<IllegalArgumentException> {
            NetworkMonitorConfig(pollInterval = 30.seconds, wakeGap = 30.seconds)
        }
    }
}
