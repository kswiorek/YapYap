package org.yapyap.wiring

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AndroidProcessEndsTest {
    @Test
    fun mainThread_dumpOfSeveralThreads_isTheMainOneOnly() {
        val dump = """
            ----- pid 1 at 2026-12-27 -----

            "Signal Catcher" daemon prio=10
              at nothing

            "main" prio=5 tid=1 Blocked
              at org.yapyap.Something

            "worker" prio=5
              at elsewhere
        """.trimIndent()

        assertEquals("\"main\" prio=5 tid=1 Blocked\n  at org.yapyap.Something", mainThread(dump.lineSequence()))
    }

    @Test
    fun mainThread_dumpWithoutIt_isNull() {
        assertNull(mainThread(sequenceOf("----- pid 1 -----", "")))
    }
}
