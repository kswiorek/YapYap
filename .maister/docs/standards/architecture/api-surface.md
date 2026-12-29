## API Surface

How `:core`'s public surface is kept deliberate. This file merges the build-config rule (`core/build.gradle.kts`), the
enforcing test (`core/src/jvmTest/kotlin/org/yapyap/PublicApiSurfaceTest.kt`) and the CI analysis into one standard. The
module layering (:composeApp depends on :core, never the reverse; :core declares zero GUI framework dependencies) is
the structural counterpart — see frontend/gui-boundary.md for the consumer-side rule.

### Explicit API mode with a whitelisted public surface for :core

All declarations in `:core` must carry explicit visibility modifiers — `explicitApi()` is enabled for the whole module,
so the `public` keyword is required and internal helpers must be marked `internal` deliberately (generated SQLDelight
sources already comply). The default is internal: a top-level declaration may only be public if deliberately listed on
`PublicApiSurfaceTest`'s two-tier whitelist (GUI API + shared-internal vocabulary kept public only for
SQLDelight-generated code); a missing modifier or an unlisted public type fails the build. The `internal` modifier spans
all core source sets but is invisible to `:composeApp`, which is exactly the GUI boundary.

```kotlin
public interface Orchestrator {                    // whitelisted GUI entry point
    public val state: StateFlow<OrchestratorState>
}
internal class DefaultDagEngine(/* … */) : DagEngine  // everything not deliberately public is internal
```
