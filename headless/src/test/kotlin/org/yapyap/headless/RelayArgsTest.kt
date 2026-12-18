package org.yapyap.headless

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RelayArgsTest {
    @Test
    fun parse_runWithOptions_givesRunWithPaths() {
        val command = parseRelayArgs(listOf("run", "--data-dir", "/srv/relay/data", "--key-file", "/srv/keys/k", "--debug"))
        assertEquals(RelayCommand.Run(RelayPaths(Path.of("/srv/relay/data"), Path.of("/srv/keys/k")), debugLog = true), command)
    }

    @Test
    fun parse_statusWithoutOptions_usesDefaultPaths() {
        assertEquals(RelayCommand.Control(RelayPaths.DEFAULT, ControlVerb.STATUS), parseRelayArgs(listOf("status")))
    }

    @Test
    fun parse_resetWithYes_givesReset() {
        assertEquals(ControlVerb.RESET, (parseRelayArgs(listOf("reset", "--yes")) as RelayCommand.Control).verb)
    }

    @Test
    fun parse_resetWithoutYes_refused() {
        assertFailsWith<IllegalArgumentException> { parseRelayArgs(listOf("reset")) }
    }

    @Test
    fun parse_keyFileInsideDataDirectory_refused() {
        assertFailsWith<IllegalArgumentException> {
            parseRelayArgs(listOf("run", "--data-dir", "/srv/data", "--key-file", "/srv/data/keyring"))
        }
    }

    @Test
    fun parse_unknownVerbOrOption_refused() {
        assertFailsWith<IllegalArgumentException> { parseRelayArgs(listOf("setup")) }
        assertFailsWith<IllegalArgumentException> { parseRelayArgs(listOf("status", "--verbose")) }
        assertFailsWith<IllegalArgumentException> { parseRelayArgs(emptyList()) }
    }
}
