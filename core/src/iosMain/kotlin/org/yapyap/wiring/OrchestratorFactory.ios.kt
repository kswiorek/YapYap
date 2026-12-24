package org.yapyap.wiring

import kotlinx.io.files.Path
import org.yapyap.orchestrator.Orchestrator

/** iOS's factory for [dataDirectory]; the iOS core is not built yet (docs/modules/mobile/plan.md, phase 10). */
public actual class OrchestratorFactory(dataDirectory: Path) {
    public actual fun create(): Orchestrator {
        TODO("[Multiplatform] Not yet implemented")
    }
}
