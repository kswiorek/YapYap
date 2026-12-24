# Spec conformance review: mobile phases 1–6

Range: `3ce8f9e0..274911c2` on `mobile` (3 commits, 177 files). Spec: `docs/modules/mobile/plan.md` (status table, owner
decisions, ground rules, current state, phases 1–6 briefs and outcomes). No task directory and no review brief, so there
is no contract file. The findings are in `docs/history/mobile/spec-findings.json`.

**TL;DR.** Phases 1–6 are built as the plan says. The owner decisions hold in code: always-on is the default
background mode, the catalog has no Play Services, phones do not relay for others by default, and backup is off.
Nothing is critical. Three warnings:

- The always-on node service can fail to start when the node reaches Running after the app has left the screen.
- `guide.md` §5 and `gui-api.md` still say `MainActivity` builds the factory.
- A new frontend standard makes a claim about `YapDialogCard` that six dialogs contradict.

There are also eight info items: two narrow lifecycle races and an over-broad lock claim, plus stale docs and claims
with no recorded evidence.

Counts: critical 0 · warning 3 · info 8.

## Rules (quoted) and where the code enforces them

| # | Rule (source) | Enforced at |
|---|---|---|
| R1 | "Background behaviour is a user setting with two modes: *always-on* (a foreground service keeps Tor and the node running; the default) and *periodic sync* (WorkManager wakes the node every ≥ 15 min)" (owner decision 2) | `gui/prefs/UiPreferences.kt` `NotificationPrefs.background = ALWAYS_ON`; `NotificationsPane.kt` (Android only via `backgroundModeChoice()`); `BackgroundRunner.kt` (15 min `MIN_PERIODIC_INTERVAL_MILLIS`, `CONNECTED`, `KEEP`). **One gap: SPEC-1** |
| R2 | "no dependency may pull in Google Play Services" (owner decision 4) | `libs.versions.toml` has no gms or firebase entry. The transitive check is claimed in the Phase 1/4 outcomes and was not re-run here |
| R3 | "Phones don't relay for others unless their user opts in … off by default on phones and on elsewhere; off, a device reports an availability of 0" (owner decision 5) | `wiring/RuntimeConfig.kt:24` `runtimeDefaultsFor`; `wiring/VaultGraph.kt` passes it to `ConfigStore`; `wiring/Settings.kt` `relayForOthers` USER field; `routing/presence/PingProvider.kt:135`. Tested in `SettingsTest`, `PingProviderTest` |
| R4 | "Platform code takes one of the two shapes in guide §5 … A platform supplies primitives, never components." (ground rules) | `OrchestratorFactory.android.kt` `AndroidPlatform` supplies the 7 `Platform` members; `AndroidNetworkMonitor.of` is process-wide |
| R5 | "The governance tests stay green … `GuiApiBoundaryTest` (which scans `androidApp/src` too)" (ground rules) | `GuiApiBoundaryTest.guiSources()`; `jvmTest` inputs in both module scripts; `ArchitectureTest` reads every `*Main`, including `jvmCommonMain` |
| R6 | "without either, `:androidApp` is left out and the multiplatform modules build without their Android target" (ground rules) | `settings.gradle.kts` `enableAndroid` → `gradle.extra`; module scripts guard every Android block |
| R7 | "Backup off … Keystore keys never restore, so a restored database would be useless" (Phase 2 step 4) | `androidApp/src/main/AndroidManifest.xml` `allowBackup="false"` + `xml/data_extraction_rules.xml`; keyring under `noBackupFilesDir` |
| R8 | "An AES-256-GCM key in AndroidKeyStore wraps the secrets, stored under `noBackupFilesDir`. It honours `keyringServiceName()` namespaces and stable `KeySlot` names" (Phase 2 step 3) | `crypto/AndroidKeystoreKeyringSessionFactory.kt` (namespace via `keyringServiceName`, AAD = service+account). Device tests cover all but the AAD-rename claim (**SPEC-11**) |
| R9 | "Same hex-string passphrase …, WAL and foreign keys on, one connection" / "the corruption handler never deletes the file" (Phase 2) | `persistence/AndroidEncryptedDriverFactory.kt`; `AndroidEncryptedDriverFactoryTest` |
| R10 | "Its media methods report 'not built'" (Phase 2 step 3) | `media/AndroidMediaNative.kt` `notBuilt()`; `initializeWebRtc` once per process |
| R11 | "`YapYapApplication` creates the one `YapSession`; `MainActivity` only renders it … builds the `OrchestratorFactory` too, and `:androidApp`'s dependency on `:core` … goes" (Phase 3 step 1) | `YapYapApplication.kt`; `androidApp/build.gradle.kts` depends on `projects.composeApp` only. **Docs still say otherwise: SPEC-2** |
| R12 | "`App` starts the session only if nothing has (the service may have), since a second `start()` would boot the core twice" (Phase 3 outcome) | `App.kt` `if (session.orchestrator == null) session.start()`; every caller of `YapSession.start` is on the main thread |
| R13 | "`specialUse` … low-importance notification"; "starts it when the node is Running and stops it when the node settles anywhere else"; "`BootReceiver` starts the service only in the always-on mode" (Phase 3/4) | Manifest service + property; `NodeService.kt`; `BackgroundRunner.kt:91-104`; `BootReceiver.kt`. **SPEC-1** |
| R14 | "`MainActivity` asks for the battery exemption only in the always-on mode", once (Phase 4 outcome) | `MainActivity.askBatteryExemption` (mode check + `SharedPreferences` flag) |
| R15 | "one notification per room (tag = room id) … `openRoomFrom` ignores other intents and ones replayed from recents"; "Without the notification permission … nothing is posted" (Phase 3) | `NotificationSink.android.kt` (`roomKey` tag, data-URI pending intent, `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` check, `mayPost()`) |
| R16 | Periodic: "the node stops a minute after the app leaves the screen"; "the node stops when the last one ends while the app is off screen and the mode is still periodic, also when WorkManager cancels a worker" (current state / Phase 4) | `BackgroundRunner.hold`/`linger`. **Narrow gaps: SPEC-4** |
| R17 | "Boots, stops and resets now hold one lock, so a stop asked for during a boot waits for it" (Phase 4 outcome) | `YapSession.lifecycle` Mutex in `start`, `stopNode` and `resetAndReboot`; **not in `stop`/`awaitStop`: SPEC-5** |
| R18 | "Compact < 600 dp, Medium < 1024, Expanded < 1150, Wide" (current state; Wide at 1150 by recorded decision, Phase 5 outcome) | `components/WidthClass.kt`, `WidthClassTest`; measured once at `AppRoot`; no other width breakpoint remains |
| R19 | "the last one composed and enabled wins. Every `ScrimOverlay` takes back (it dismisses, or swallows it …), settings pop a pushed pane first, and the stacked shell walks outwards" (current state) | `ScrimOverlay.kt`, `SettingsModal.kt` (`BackPressHandler(enabled = compact && pushed)`), `MainShell.kt:434-442`, `Lightbox`, `InboxPopout`, stream full view |
| R20 | "Dialogs that use `components/YapModal.kt` (create room, quick switcher, profile editor, sponsor, the invite overlay) and settings fill a Compact window; the recovery-key modal stays a card" (current state) | `YapModal.kt` and its five users; `SettingsModal` fills a Compact window. **The standard written alongside it over-claims: SPEC-3** |
| R21 | "input-dependent behaviour asks `touchInput()` …, sizes ask the width class … Messages are not selectable on touch. Settings hide Keybinds, 'Send with Enter' and push-to-talk" (Phase 6) | `TouchInput.*.kt`; `MessageRow` (long-press), `MessageGroup` (no `SelectionContainer`), `ChatComposer` (send button), `SettingsModal`/`ChatPane`/`VoicePane`; `RoomList`/`ChatHeader` sizes from `LocalWidthClass` |
| R22 | "a percent sign is a single `%`" / "`checkComposeStringValues` refuses `%%`" (Phase 6) | `composeApp/build.gradle.kts` `checkComposeStringValues`; no `%%` left in `composeResources` |
| R23 | "Each phase ends by updating this file's status table, `docs/guide.md` §8 and any doc whose subject it changed." (ground rules) | Mostly done. **Gaps: SPEC-2, SPEC-3, SPEC-6…SPEC-9** |

## Findings

### Warning

**SPEC-1: the always-on node service is not started when the node reaches Running after the app has left the screen**
(`composeApp/src/androidMain/kotlin/org/yapyap/NodeService.kt:85-90`,
`composeApp/src/androidMain/kotlin/org/yapyap/BackgroundRunner.kt:94`; correctness)

- **Rule.** Owner decision 2: "always-on (a foreground service keeps Tor and the node running; the default)". The
  current state says "`NodeService` … runs while the node is Running".
- **Code.** `keepServiceWithNode` calls `NodeService.start` only on `OrchestratorState.Running`. `NodeService.start`
  swallows the `IllegalStateException` (`ForegroundServiceStartNotAllowedException`) that Android 12+ throws for a
  start from the background without the battery exemption. Its KDoc says every start that can land in the background
  "find[s] the service already running". It misses this path: the user opens the app, then leaves while the node is
  still `Starting` (a cold SQLCipher open with fold replay can take longer than the few-second grace after leaving).
  The node then reaches `Running` in the background, the start is refused, and no service runs. Android freezes the
  cached process, so messages stop arriving until the app is opened again, and nothing reports the failure. The plan
  checked the exemption-less sticky restart, but not this path.
- **Fix.** Start the service while the app is still visible:
  - in the always-on mode, on `Starting` (or when the activity resumes and the node is `Created`/`Starting`);
  - keep stopping it on `SetupRequired`/`ResetRequired`/`Failed`/`Stopped`, so a device without an account shows it
    only for the boot;
  - correct the KDoc on `NodeService.start`;
  - add the "leave during boot without the exemption" check to the Phase 3/4 device checks.

**SPEC-2: `guide.md` §5 and `gui-api.md` say `MainActivity` builds the factory, and that `YapSession` calls
`create()` on each start** (`docs/guide.md:265`, `docs/modules/gui-api.md:22-23`; docs)

- **Rule.** Phase 3 step 1: "`YapYapApplication` then builds the `OrchestratorFactory` too". Ground rule: same-change
  docs. guide.md is the rules-of-the-code, and a disagreement between code and doc is a bug.
- **Docs and code.**
  - guide.md says "the GUI's platform entry point (`main.kt`, `MainActivity`, `MainViewController`) builds it".
  - gui-api.md says "The platform entry point (`main.kt`, Android's `MainActivity`, iOS's `MainViewController`)
    builds the factory and hands it to `YapSession`, which calls `create()` on each start."
  - In the code, `YapYapApplication.onCreate` builds it (`YapYapApplication.kt:29`).
  - `YapSession.start()` (`YapSession.kt:158`) calls `create()` only on the first call and later re-runs `start()`
    on the same instance.
- **Fix.**
  - In both docs, replace `MainActivity` with `YapYapApplication` (the `Application`, so the session outlives every
    activity).
  - In gui-api.md, change "calls `create()` on each start" to "creates the orchestrator on its first start and
    restarts that instance afterwards".

**SPEC-3: the new responsive standard says only the recovery-key modal uses `YapDialogCard` directly; six dialogs
do** (`.maister/docs/standards/frontend/responsive.md:44`, `:56`; docs)

- **Standard.** The rule reads "Use `ScrimOverlay` with `YapDialogCard` directly only for a card that must stay a
  card on a phone (the recovery-key modal)". The evidence line says "only `RecoveryKeyModal` uses `YapDialogCard`
  directly".
- **Code.** These also put a `YapDialogCard` in a `ScrimOverlay`:
  - `components/ConfirmDialog.kt:45`
  - `screens/shell/IncomingCallDialog.kt:58`
  - `screens/shell/ScreenPicker.kt:111`
  - `screens/shell/RoomMemberDialogs.kt:126` (`AddMembersDialog`), `:267` (`MemberActionDialog`) and `:377`
    (`LeaveRoomDialog`)

  `docs/modules/gui/10-windows.md` already says "The recovery key (W4) and confirm dialogs stay cards".
- **Fix (pick one).**
  - Move `AddMembersDialog` (a roster that wants the full height on a phone) and, if wanted, the member-action and
    leave dialogs onto `YapModal`, then list the remaining deliberate cards in the rule and the evidence (recovery
    key, confirm, incoming call, screen picker).
  - Or keep them all as cards and reword the rule and the evidence to name every exception.

### Info

**SPEC-4: periodic mode decides "stop" and "hold" outside the lifecycle lock**
(`composeApp/src/androidMain/kotlin/org/yapyap/BackgroundRunner.kt:80-83`, `:131-141`;
`composeApp/src/commonMain/kotlin/org/yapyap/gui/session/YapSession.kt:178-179`; correctness)

- **Rule.** "The node stops a minute after the app leaves the screen", and only "while the app is off screen and the
  mode is still periodic".
- **Path (a): an unheld node stays up.** A sync window ends and `stopNode()` takes the lock (`Stopping`). The user
  opens the app (`startNode` queues `session.start()` behind the lock) and leaves again within seconds. `linger()`
  sees `Stopping`/`Stopped` and returns without a hold. The queued start then boots the node off screen with no hold,
  and it stays up until the next sync run's hold ends (15–46 min).
- **Path (b): a node stopped on screen.** `hold` reads `windowFocused`/mode, then waits on the lock in `stopNode()`.
  If a boot holds the lock and the user returns meanwhile, the stop still runs and the user sees the Stopped screen.
  The same applies to a switch to Always on during the wait.
- Both paths are narrow, which is why this is info.
- **Fix.**
  - Make the decision under the lock, e.g. `stopNodeIf { holds == 0 && periodic && !windowFocused }` evaluated inside
    `lifecycle.withLock`.
  - Let `linger()` hold whenever a start is pending or the node is not `Stopped`. Or have `runWhileOnScreen`
    re-enqueue the linger once a queued start lands while the app is off screen.

**SPEC-5: "Boots, stops and resets now hold one lock" is broader than the code** (`docs/modules/mobile/plan.md:649`;
`YapSession.kt:193` `stop()`, `:206` `awaitStop()`; correctness)

- `stop()` and `awaitStop()` call `orchestrator?.stop()` without `lifecycle`. `DefaultOrchestrator.stop()` returns at
  once unless `Running` (`DefaultOrchestrator.kt:161`). A desktop window closed while the node is `Starting`
  therefore "finds nothing to stop", which is exactly the case the lock was added for.
- The desktop behaviour predates the branch, but the outcome claims the lock covers stops.
- **Fix.** Take the lock in `awaitStop()` (the caller's `SHUTDOWN_TIMEOUT` already bounds it) and in `stop()` (which
  has no callers: remove it, or lock it). Or narrow the plan's sentence to `stopNode` and resets.

**SPEC-6: `docs/modules/gui/10-windows.md` still says the keyboard inset is Phase 6** (`docs/modules/gui/10-windows.md:56-57`; docs)

- The doc reads "the shell is padded by the system bars and the display cutout; the keyboard (`ime`) is Phase 6".
- Phase 6 made `AppRoot` pad by `WindowInsets.safeDrawing`, which includes the IME (`App.kt`), with `adjustResize`
  in the manifest.
- **Fix.** "As built (Phases 5–6): `AppRoot` pads by `safeDrawing` (system bars, cutout and the soft keyboard);
  `adjustResize` in the manifest."

**SPEC-7: `docs/modules/gui/07` says `NodeService` keeps the process alive whenever the node runs**
(`docs/history/gui/07-implementation-plan.md:59`; docs)

- The doc reads "While the node is Running, `NodeService` (a foreground service) keeps the process alive". That is
  true only in the always-on mode since Phase 4: periodic mode runs no service (`BackgroundRunner.runWhileOnScreen`).
- **Fix.** Add "in the always-on background mode; the periodic mode has no service and syncs through WorkManager".

**SPEC-8: `docs/modules/gui/08` gives the periodic cadence as "~15 min"** (`docs/modules/gui/08-feature-readiness.md:121`; docs)

- The doc reads "periodic (WorkManager sync every ~15 min)". The plan's measurement, the setting's text and
  `docs/modules/gui/05-settings.md` all say every 15 to 45 minutes, less often in Doze.
- **Fix.** "every 15 to 45 minutes".

**SPEC-9: the INDEX summaries of the vision and the roadmap are stale** (`.maister/docs/INDEX.md:35-36`, `:45-46`;
docs)

- The vision summary still reads "desktop works end-to-end, mobile behaviors not done". `vision.md` now says the core
  runs on Android with background modes, notifications and a touch shell.
- The roadmap summary still lists "medium priorities (mobile behaviors, …)" and owner-selected priorities without the
  mobile version. The branch removed that medium item and added "Mobile version" as a high priority.
- **Fix.** Refresh both summaries:
  - "Android core, background modes, notifications and compact/touch shell built; file pickers and calls not built;
    iOS compiles";
  - "high: mobile version (docs/modules/mobile/plan.md)"; medium: "re-enable desktop ProGuard".

**SPEC-10: `guide.md` §8 lists "WebRTC data channels" as working on Android with no recorded check**
(`docs/guide.md:435`; tests)

- No phase 1–6 outcome records a WebRTC link or a data-channel transfer on Android:
  - Phase 2's 20 KB file is a small-file transfer;
  - the current state calls the Android WebRTC sender actuals "untested";
  - Phase 7's exit is the first to require "a file above the small-file limit transfers over the WebRTC pull path".
- **Fix.** Either record the check (a direct link to the desktop opening on Android in a two-node run), or move
  "WebRTC data channels" from the working list to "built, checked in Phase 7".

**SPEC-11: the keyring's AAD binding is claimed but not tested** (`docs/modules/mobile/plan.md:482`;
`core/src/androidDeviceTest/kotlin/org/yapyap/crypto/AndroidKeystoreKeyringSessionFactoryTest.kt`; tests)

- The plan says "the service and account are the AAD, so an entry copied onto another name does not open". The
  device tests cover a flipped ciphertext byte (`getPassword_tamperedEntry_throws`) and namespaces, but not an entry
  renamed to another service/account.
- **Fix.** Add `getPassword_entryCopiedToOtherName_throws`: write slot A, copy its file to slot B's file name, then
  assert that reading B fails.

## Requirements and stories

Each phase's steps are built as briefed or differ by a recorded decision:

- Wide at 1150 dp;
- navigationevent-compose in place of CMP `BackHandler`;
- the calls channel deferred to Phase 8;
- no drawer edge swipe;
- Tor exec on Android;
- `FileAppLogger` with a logcat console in place of an `AndroidAppLogger`;
- the network monitor's sleep clock on `elapsedRealtime`.

Two items are open and honestly recorded as open, so they are not findings: the always-on battery measurement
(Phase 4 exit, a TODO in the plan and the status table), and the owner's real-desktop-GUI and arm64 checks.

The stories (onboard and message Android ↔ desktop; notification → room; rotation, reboot and update keep the node;
choose a background mode; phone shell destinations and back paths; long-press, send button, emoji sheet, keyboard)
follow through the code to the stored and shown result. The only break is the background-start path in SPEC-1.
