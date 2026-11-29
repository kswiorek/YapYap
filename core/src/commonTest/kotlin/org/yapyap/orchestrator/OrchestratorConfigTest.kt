package org.yapyap.orchestrator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OrchestratorConfigTest {
    @Test
    fun maxConcurrentImports_defaultsToTwo() {
        assertEquals(2, OrchestratorConfig().maxConcurrentImports)
    }

    @Test
    fun maxConcurrentImports_rejectsZero() {
        assertFailsWith<IllegalArgumentException> { OrchestratorConfig(maxConcurrentImports = 0) }
    }
}
