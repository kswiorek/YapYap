## YapYap GUI API (PoC handoff)

`:core` is a library. The GUI in `:composeApp` talks to it through exactly three types —
`OrchestratorFactory` (in `org.yapyap.wiring`), `Orchestrator`, `OrchestratorRuntime` — plus the service interfaces
the runtime exposes and the vocabulary types in their signatures. Everything else in `:core`
is `internal` and invisible to this module. **If you need something that isn't reachable
through the runtime, that is a missing runtime API — ask, don't bypass.**
`GuiApiBoundaryTest` fails the build on any other `org.yapyap.*` import.

### Bring-up sequence

```kotlin
val orchestrator = OrchestratorFactory(
    dataDirectory,
    NodeMode.FULL_CLIENT,
    // loopback defaults to NONE (real Tor/WebRTC), keyringNamespace to null (legacy keyring).
).create()
orchestrator.start()                    // boot recovery → router → domain loops
val runtime: OrchestratorRuntime = orchestrator.runtime()
```

- `dataDirectory` holds `vault.db*`, `tor/`, `logs/`, `state.toml`, `userSettings.toml`
  (per platform). Key material lives in the OS keyring under service `org.yapyap`
  (suffixed per `keyringNamespace` when set) — never in the data directory.
- `orchestrator.state: StateFlow<OrchestratorState>` drives top-level UI:
  `Created → SetupRequired → Starting → Running`, plus `Stopping/Stopped`,
  `ResetRequired(reason)` and `Failed(cause)`. While `Starting`,
  `orchestrator.bootProgress: StateFlow<BootProgress>` reports the phase (`BootPhase`: transports → database → router →
  folds → ready) plus
  `roomsDone/roomsTotal` during the room-fold sweep — render it instead of a
  static spinner. A second process on the same `dataDirectory` fails fast
  into `Failed` with "already using this data directory" (single-instance
  file lock, held until `resetApp()` wipes); `resetApp()` refuses while held
  elsewhere.
- First launch lands in `SetupRequired`: call
  `completeSetup(intent): SetupResult` with one of `SetupIntent.Genesis`
  (new standalone network), `.NewAccountFirstDevice` (join with a new account),
  `.AddDeviceToExistingAccount`, or `.ImportAccountRecoveryKey` (recovery).
  The result carries the `Invite?` to render as a sponsor QR (null where there is
  no sponsor) and the account `recoveryKey` (show once, tell the user to store it).
- `resetApp()` wipes local persistence and lands in `Stopped`. Callable from
  `ResetRequired`, `Stopped`, `Failed` or `SetupRequired` only — never from
  `Running`/`Starting`. Call `start()` next: it reopens the database,
  recreates `vault.db`/schema + `logs/`/`tor/`, and re-diagnoses into
  `SetupRequired` on the fresh directory — only then call `completeSetup()`.
  (Calling `completeSetup()` directly after `resetApp()` on the same instance
  fails fast: the in-memory DB handle is dead after the wipe.)
  After a self-removal or self-ban the fold flips state to
  `ResetRequired`; observe `state` until `resetApp()`.
- `orchestrator.onboardingState: StateFlow<OnboardingState>` mirrors newcomer progress
  on every node (also headless relays, which have no runtime).

### Local dev profile (two instances, no Tor)

For GUI work without a reachable Tor network, each instance gets its own isolated
profile — separate data dirs plus loopback transport and a distinct keyring
namespace. On desktop, pass CLI flags (or use the shared `YapYap dev-a (local)` /
`YapYap dev-b (local)` run configurations, which bake them in):

```
YapYap --data-dir .yapyap-dev-a --loopback --keyring-ns dev-a
YapYap --data-dir .yapyap-dev-b --loopback --keyring-ns dev-b
```

This is equivalent to constructing the factory directly (the only way on
Android/iOS, which have no CLI):

```kotlin
OrchestratorFactory(dirA, NodeMode.FULL_CLIENT, LoopbackTransport.TOR, "dev-a")
OrchestratorFactory(dirB, NodeMode.FULL_CLIENT, LoopbackTransport.TOR, "dev-b")
```

- `loopback = LoopbackTransport.TOR` swaps the Tor daemon for a localhost-TCP
  backend (`loopback-<port>.onion` endpoints, `start()` returns in milliseconds,
  nothing written to disk). The envelope codec, routing, and E2EE above it are
  identical to production; only anonymity and transport-layer authenticity are absent.
  `WEBRTC`/`ALL` are reserved and fail fast — WebRTC stays real (localhost
  candidates work without Tor).
- Distinct `keyringNamespace` values (`"dev-a"` vs `"dev-b"`) give each instance its
  own OS-keyring service (`org.yapyap.dev-a`, …). Without this, the second
  instance's genesis overwrites the first's master/device keys while each keeps its
  own `vault.db`. `null` keeps the legacy shared service (production default).
- Pair the instances through the normal invite flow: genesis on A, join on B via
  invite bytes — endpoints propagate over the loopback transport, no manual entry
  needed. Switching back to real backends heals persisted loopback endpoints from
  authenticated inbound traffic (`PEER_ENDPOINT_HEALED`).
- Any GUI running loopback must show a visible "LOCAL — no anonymity" marker so a
  dev build is never mistaken for a real one.

### The eight services (`runtime.*`)

| Service      | Owns                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
|--------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `messaging`  | Send text and files, room windows (`openRoom` + `close`), previews, typing, incoming events. Send takes `Message(content, pickedFiles)`: picked files are imported (hashed into the file store, copy or reference) and published as attachment references — the only send path for messages with files. Max length: `maxTextMessageBytes`; text plus encoded attachments must fit the message frame budget (checked before any import). Sends with files are asynchronous: `sendMessage` checks the budget and returns `Preparing(sendId)` at once; hashing runs afterwards; the message lands with the files that prepared (all-refused sends nothing, even with text). Until then the GUI reads per-file progress and the final state from `outgoingSends` (`OutgoingSend`/`OutgoingFile`/`OutgoingSendState`); `acknowledgeSend(sendId)` removes a report and cancels one still preparing. A send ends `Sent(messageId)` (every file listed, refused ones with their refusal) or `Failed(refusal?)` until acknowledged; nothing is removed on a timer. If the app stops mid-hash the send is lost (in-memory only, partial copy deleted on next start). A failed DAG append releases the imported copies, so no orphan copy remains. Re-pull `roomPreview` on `incomingMessageEvents` (the event carries no content by design). `Message` also takes `replyTo` (a quoted message), `threadRoot` (post in the thread started from that message; a message inside a thread stands for its thread's root) and `threadName` (on the message that starts a thread, at most `maxThreadNameChars`, longer is `TooLarge`). `openRoom`'s window is the main chat: thread messages are left out and a thread's root carries its `ThreadSummary` (reply count, latest activity, name), kept current. `openThread(roomId, root)` is one thread's window (root excluded) and `threads(roomId)` lists them, latest first. `getMessage(id)` reads one message (a reply's quote, a thread's root) and returns null for an unknown or hidden one. `PickedFile.mediaSize` / `MessageAttachment.mediaSize` carry an image's or video's size as shown. `search(query, roomId = null, limit = 50)` is the full-text search over message text, thread names and attachment file names, across all rooms or one: `query` is plain user input (cut into words, each a prefix match, all must match; case and diacritics ignored; never FTS syntax), the result is `MessageSearchHit(roomId, item)` best match first then newest, under the same render policy as the room windows (hidden messages are never hits), and empty for input without a letter or digit. A hit's `item.threadRoot` says which thread to open it in. |
| `files`      | What this device has of each file and the user's say over it. `fileState(fileId)` is one `FileState`: `Available(source)` (a path or content URI to preview or open), `Receiving(receivedBytes, totalBytes, stalled)`, `Requesting(unavailable)`, `NotDownloaded`, `NoSpace` or `Failed` — the last three all offer `downloadFile`. `storedFiles()` lists everything this device stores (copies, references, downloads in progress; deleted files never) with `storage` and the `origin` message, for the files page. `fileChanges` is a hot `Flow<FileId>`: re-read the file's state when it names it (it fires on every progress step — conflate). `downloadFile`/`cancelDownload`/`deleteFile` per file id; delete leaves a marker so the file is not re-downloaded until `downloadFile`. Sending goes through `messaging`; a message's attachments are on `MessageDisplayItem.Text.attachments`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `rooms`      | Room list (`rooms`), headers (`room`), creation, membership/admin ops, leave (+owner handover via `successorAccountId`). Refusals are values (`RoomEventOutcome.Refused`); infra failures throw.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `identity`   | Read-only roster: `accounts`, `localAccount`, `account(id)` (null → render "unknown author"). Mutations live in `admin`/`account`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `admin`      | Admin-gated global mutations. Gate admin UI on `localIsAdmin` (live).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `account`    | Self-service: remove own devices / this device / own account. Last-device removal requires the recovery key (`RecoveryKeyRequired`).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `onboarding` | Sponsor side: `sponsorNewcomer(inviteBytes, admin)` for scanned QR bytes; `newcomerCancelOnboarding()` for the cancel button. Newcomer progress is `newcomerState`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `config`     | Live user settings (`settings`) + `update(id, value)` (`null` clears the override).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |

All service calls are `suspend` (infra failures throw); domain refusals are sealed
outcome values, never exceptions. Flows are hot — collect them from a coroutine scope (`:composeApp` declares its own
`kotlinx-coroutines-core` for this; `:core` does not
leak its dependencies).

### Vocabulary types (importable)

Entry points: `OrchestratorFactory` and its dev option `LoopbackTransport` (both in `org.yapyap.wiring`, which
picks the backends), and from the `org.yapyap.orchestrator` root package `Orchestrator`, `OrchestratorState`,
`BootProgress`, `BootPhase`, `NodeMode`, `SetupIntent`, `SetupResult`, `BootstrapEndpoint`, `OnboardingState`,
`ResetReason` and the transport-status types. Then the `runtime.*` service
interfaces (`MessagingService` with `Message`/`PickedFile`/`FileSource`/`OutgoingSend`/`OutgoingSendState`/
`SendMessageResult`/
`SendRefusal`, `MessageDisplayItem` with `MessageAttachment`/`MediaSize`/`ThreadSummary`, `MessageSearchHit`, `FileTransferService` with
`FileState`/`StoredFile`/
`FileOrigin`/`FileStorage`, …), and the shared identifiers/enums: `PeerId`,
`RoomId`, `MessageId`, `TorEndpoint`,
`AccountId`, `FileId`, `DeviceType`, `RoomType`, `RoomMemberRole`, `RoomMemberStatus`,
`AccountRole`, `IdentityStatus`, plus the settings types (`Setting`, `ConfigValue`,
`UpdateResult`, `Number/Text/Toggle/PeriodSetting`). This list mirrors the
`GuiApiBoundaryTest` allow-list exactly — importing anything else fails the build.

The GUI reuses these core types; it does not mirror them in a GUI package. Shared identifiers and chain enums
mean the same to both sides, and a new enum value should break the GUI's `when`. Add a separate API type only
when the two sides really differ (the GUI needs a value the core doesn't have, or must not see one the core
has). The GUI never imports from orchestrator sub-packages: a type the GUI needs lives in the root package or
under `runtime`. Nothing in the list names a transport except the dev-only `LoopbackTransport`, which the
composition root consumes.

Notes:

- `RoomId.GLOBAL` is the control room (never listed). `RoomType.UNKNOWN` is a
  provisional marker — filter it until genesis folds (see `RoomService.rooms` docs).
- Invites travel as opaque bytes (`SetupResult.inviteBytes` → QR →
  `sponsorNewcomer(inviteBytes)`); undecodable bytes are refused as
  `MalformedInvite(MALFORMED_BYTES)`. The GUI never inspects invite contents.
- `RoomMemberView` / `AccountView` / `DeviceView` carry chain-derived `role`/`status`;
  `OWNER` implies admin everywhere.

### Non-goals / where things deliberately live elsewhere

- Message ordering for the chat list is composed in the GUI from
  `MessagingService.roomPreview` (the room service owns no message reads).
- `RoomType`/`DeviceType` `wireValue`s, `InviteDefect`, refusal reasons: display
  strings are a GUI concern; the backend returns typed values, never copy.
- Anything under `org.yapyap.persistence`, `routing`, `transport`, `crypto`,
  `protection`, `logging`, or the orchestrator's `dag`/`fold`/`pipeline`/`sync`
  packages is unreachable by design. A few shared-vocabulary types are technically
  `public` outside the list above (SQLDelight-generated code references them);
  they are still forbidden to the GUI by `GuiApiBoundaryTest`.
