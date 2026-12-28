## State

How GUI state is organized in the Compose app. This file derives from the code's own patterns (gui/state, gui/session,
gui/platform), corroborated by docs/modules/gui-api.md ("Flows are hot — collect them from a coroutine scope") and the
ConfigStore StateFlow-distribution pattern in the core.

### Controller pattern: constructor scope + services, StateFlow exposure, runCatching error surfacing

GUI state lives in screen-scoped controller classes that take (CoroutineScope, OrchestratorRuntime services) via
constructor, keep private `MutableStateFlow` backing fields, expose `StateFlow`, and launch collection/send jobs on the
injected scope. The process-level `YapSession` owns the app CoroutineScope and the Orchestrator, created in `main()`/
`Application` — never in composition. Calls into core are wrapped in `runCatching` and failures surface as toast
messages or state error fields — never silent, never thrown into composition.

Sources: code · confidence 82.
Evidence:

- 4 of 4 GUI controllers follow the pattern: ChatController, RoomsController, SetupController, UiPreferencesController
  (constructor scope + services, private MutableStateFlow, public StateFlow).
- 12 of 47 GUI files wrap core interaction in `runCatching`; YapSession.resetAndReboot/start surface failures via
  `showToast`, ChatController maps exceptions into `ChatUiState.openError`/`sendError`.
- YapSession.kt: "Process-level session: owns the Orchestrator, the app CoroutineScope … created in main ()
  /Application/MainViewController, never in composition."

```kotlin
class ChatController(
    private val scope: CoroutineScope,
    private val runtime: OrchestratorRuntime,
    private val roomId: RoomId, /* … */
) {
    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()
}

runCatching { orch.start() }
    .onFailure { showToast("Startup failed: ${it.message}") }  // YapSession
```

### System-screen results: a process-level bridge on a cancellable continuation

A result from a system screen (a file picker, a save dialog, any Android ActivityResult) is awaited through a
process-level bridge, an `object` in the platform source set whose launchers every activity instance registers in
`onCreate` (never a composable), with a callback for results nobody claims. A suspend call waits on a cancellable
continuation (`suspendCancellableCoroutine`) that the launcher callback resumes only while `isActive`; never a
`CompletableDeferred`. A result whose caller is gone is passed on (a pick is offered as a share into a room) or
cleaned up (a save document the system already created empty is deleted), never dropped. Why: Android may recreate
the activity while the screen is open (a dark-mode switch); Compose cancels the waiter at once but its `finally`
cleanup runs only at the next dispatch, so `CompletableDeferred.complete` still returns true for a dead waiter and
the result is lost; the result itself reaches the new activity, as the result registry keys launchers deterministically.
Scope: every platform action awaiting a system screen, later ones too (camera, QR scanner, awaited permissions).

Sources: code · docs/modules/gui/11-files-and-embeds.md §3.6 (Android notes) · docs/modules/mobile/plan.md (Phase 7 outcome).
Evidence:

- `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/DocumentRequests.kt`: the bridge (`register`,
  `openDocuments`, `createDocument`).
- `composeApp/src/androidMain/kotlin/org/yapyap/gui/platform/IntentRequest.kt`: the same for one screen started for an
  answer that needs no cleaning up; `QrScanRequests` and `ScreenCaptureRequests` hold one each.
- `androidApp/src/main/kotlin/org/yapyap/MainActivity.kt` registers the bridge in `onCreate`:
  `DocumentRequests.register(this) { ShareIntents.offer(session, it) }`.
- A pick made while the activity was recreated was lost with a `CompletableDeferred` and arrives with the cancellable
  continuation (checked on the emulator by switching dark mode mid-pick).

```kotlin
suspend fun openDocuments(): List<Uri> = withContext(Dispatchers.Main) {
    suspendCancellableCoroutine { waiter ->
        picking?.cancel()
        picking = waiter
        openLauncher.launch(arrayOf("*/*"))
    }
}
// in register(activity, unclaimed), called from the activity's onCreate:
activity.registerForActivityResult(OpenMultipleDocuments()) { uris ->
    val waiter = picking.also { picking = null }
    if (waiter?.isActive == true) waiter.resume(uris)
    else if (uris.isNotEmpty()) unclaimed(uris)
}
```
