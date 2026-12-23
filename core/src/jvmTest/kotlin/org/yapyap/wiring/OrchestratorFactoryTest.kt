package org.yapyap.wiring

import kotlinx.io.files.Path
import org.yapyap.orchestrator.NodeMode
import kotlin.test.Test
import kotlin.test.assertFailsWith

class OrchestratorFactoryTest {
    @Test
    fun constructor_keyFileInsideDataDirectory_refused() {
        assertFailsWith<IllegalArgumentException> {
            OrchestratorFactory(Path("/srv/data"), NodeMode.HEADLESS_RELAY, keyFile = Path("/srv/data/keyring"))
        }
    }

    @Test
    fun constructor_keyFileBesideDataDirectory_accepted() {
        OrchestratorFactory(Path("/srv/data"), NodeMode.HEADLESS_RELAY, keyFile = Path("/srv/data-keys/keyring"))
    }
}
