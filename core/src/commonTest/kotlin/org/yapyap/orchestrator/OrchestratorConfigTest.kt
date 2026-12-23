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

    @Test
    fun offeredServices_turnServer_waitsForItsCredentials() {
        val urls = listOf("turn:relay.example:3478")
        assertEquals(emptyList(), OrchestratorConfig(iceServerUrls = urls).offeredServices)
        assertEquals(emptyList(), OrchestratorConfig(iceServerUrls = urls, iceServerUsername = "user").offeredServices)
        assertEquals(
            1,
            OrchestratorConfig(iceServerUrls = urls, iceServerUsername = "user", iceServerCredential = "secret").offeredServices.size,
        )
    }

    @Test
    fun iceServerUrls_rejectsAPortOutOfRange() {
        assertFailsWith<IllegalArgumentException> { OrchestratorConfig(iceServerUrls = listOf("stun:relay.example:80800")) }
    }
}
