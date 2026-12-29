## GUI Boundary

How the Compose GUI consumes the core. This file derives from docs/modules/gui-api.md (the authoritative GUI API contract),
corroborated by the enforcing tests (`composeApp/src/jvmTest/kotlin/org/yapyap/GuiApiBoundaryTest.kt`,
`core/src/jvmTest/kotlin/org/yapyap/PublicApiSurfaceTest.kt`) and the build configuration. The structural counterpart is
the module layering: `:composeApp` depends on `:core` (via `implementation(project(":core"))`); `:core` declares
zero GUI framework dependencies — never the reverse. `:androidApp`, the Android app around the GUI (entry activity,
manifest, packaging), depends on `:composeApp` only (`YapYapApplication` in `:composeApp` builds
`OrchestratorFactory`); it is held to the same boundary.

### GUI reaches the core through exactly three types — ask, don't bypass

`:core` is a library. The GUI in `:composeApp` talks to it through exactly three types — `OrchestratorFactory` (in
org.yapyap.wiring), `Orchestrator`, `OrchestratorRuntime` — plus the service interfaces the runtime exposes and the
vocabulary types in their signatures. Everything else in `:core` is `internal` and invisible to this module. If the GUI
needs something not reachable through the runtime, that is a missing runtime API — ask, don't bypass.
`GuiApiBoundaryTest` fails the build on any other `org.yapyap.*` import (the documented vocabulary list mirrors its
allow-list exactly); star imports of core packages are banned outright. It scans `composeApp/src` and `androidApp/src`
alike. The GUI never imports from orchestrator
sub-packages; nothing in the list names a transport except the dev-only `LoopbackTransport`.

```kotlin
import org.yapyap.orchestrator.runtime.message.SendMessageResult  // allowed
import org.yapyap.routing.*                                        // build failure
```

Source: gui-api.md.

### An interface `:androidApp` implements takes plain values

`:androidApp` sees no core type: it depends on `:composeApp` only, and `:composeApp` takes `:core` as
`implementation`, so the core's types are not on `:androidApp`'s classpath. An interface in `:composeApp` that
`:androidApp` implements (a flavor's bridge, such as the play flavor's FCM bridge) therefore takes plain values
(strings, bytes, `:composeApp`'s own types), never core vocabulary. `:composeApp` unpacks the core type at the call.
Exposing the core to `:androidApp` (`api(project(":core"))`) to get around this would widen the boundary
`GuiApiBoundaryTest` guards, so it is not done.

Seen: a first version with a core type in the interface did not compile in `:androidApp` ("Unresolved reference
'orchestrator'").

Source: owner decision, 2026-12-20; mobile/push-notifications.md, Phase P6 Status.

### Service calls are suspend; refusals are values, never exceptions

All runtime service calls are `suspend`; infrastructure failures throw, but domain refusals are sealed outcome values,
never exceptions (e.g. `Outcome.Refused`; SendRefusal values on the messaging path). GUI code must not catch
exceptions for domain refusals.

Source: gui-api.md.

### Flows are hot; the GUI collects in its own scope; :core leaks no dependencies

Core flows are hot — the GUI collects them from its own coroutine scope (`:composeApp` declares its own
kotlinx-coroutines-core for this; `:core` does not leak its dependencies).

Source: gui-api.md.

### Reuse core types; a new enum value should break the GUI's when

The GUI reuses the core's shared identifiers and chain enums; it does not mirror them in a GUI package. A new enum value
should break the GUI's `when`. Add a separate API type only when the two sides really differ (the GUI needs a value the
core doesn't have, or must not see one the core has).

Source: gui-api.md.

### The core exposes the state it has; the GUI decides how to show it

When a screen needs to know something, the core exposes state it already holds, read-only, and the GUI derives the rest:
wording, how long a hint stays, when to give up on it. New core state that only supports a view is kept to a minimum. A
setting follows the same line: it belongs in the core's config only if it changes what the core sends, stores or does,
and otherwise in `UiPreferences`.

Source: owner decision, 2026-12-21; docs/modules/mobile/push-notifications.md D29, D33.

### Display strings are a GUI concern; the backend returns typed values

`RoomType`/`DeviceType` wireValues, `InviteDefect` and refusal reasons: display strings are a GUI concern; the backend
returns typed values, never copy. Message ordering for the chat list is composed in the GUI from
`MessagingService.roomPreview` (the room service owns no message reads).

Source: gui-api.md.

### GLOBAL never listed; UNKNOWN rooms filtered until genesis; invites opaque

`RoomId.GLOBAL` is the control room and is never listed in the room list. `RoomType.UNKNOWN` is a provisional marker —
filter it until the genesis folds (RoomService filters UNKNOWN rooms from the GUI-facing room list). Invites travel as
opaque bytes; the GUI never inspects invite contents.

Source: gui-api.md.

### Loopback GUI must show a visible LOCAL marker

Any GUI running loopback (dev transport) must show a visible "LOCAL — no anonymity" marker so a dev build is never
mistaken for a real one. Loopback swaps only the Tor daemon for localhost-TCP; the envelope codec, routing and E2EE
above it are identical to production; `WEBRTC`/`ALL` loopback values are reserved and fail fast.

Source: gui-api.md — Local dev profile.

### resetApp state gates and post-reset sequence

`resetApp()` wipes local persistence and lands in `Stopped`; it is callable from `ResetRequired`, `Stopped`, `Failed` or
`SetupRequired` only — never from `Running`/`Starting`. After reset, call `start()` (it reopens/recreates the database,
schema and logs/tor, and re-diagnoses into `SetupRequired` on the fresh directory) — only then call `completeSetup()`.
Calling `completeSetup()` directly after `resetApp()` on the same instance fails fast (the in-memory DB handle is dead).
After a self-removal or self-ban the fold flips state to `ResetRequired`; observe state until `resetApp()`. A second
process on the same `dataDirectory` fails fast (single-instance file lock, held until `resetApp()` wipes); `resetApp()`
refuses while held elsewhere.

Source: gui-api.md.

### OWNER implies admin everywhere; gate admin UI on live localIsAdmin

`RoomMemberView` / `AccountView` / `DeviceView` carry chain-derived role/status; OWNER implies admin everywhere.
Admin-gated GUI surfaces must gate on the live `localIsAdmin` value.

Source: gui-api.md.

### GUI module uses default visibility (no explicitApi)

In contrast to `:core`'s explicit-API discipline (see architecture/api-surface.md), composeApp app code uses Kotlin's
default (implicit public) visibility; `explicitApi()` is not applied to the GUI module. The core boundary stays sealed
by the import allowlist tests instead of visibility.

```kotlin
class ChatController(private val scope: CoroutineScope /* , … */)  // GUI: implicit public, no explicitApi
```
