# Docs changelog

The update log kept in `.maister/docs/INDEX.md` until 2026-12-24, newest first. Git history continues it. Paths were
updated once, when files moved into `docs/history/`.

2026-12-24 — a stop hands messages over in one step: the router's `handOverUnconfirmedMessages`
within `closingHandOverBudget` also waits for the wakes phones are owed (`stopSendWait` is gone).
2026-12-24 — push simplified after a pragmatic review: one `Router.push` (`wakePhones`,
`unwakeableAccounts`, `gatewayStats`) instead of `pushGateway` and detours through `ownDevices` and `presence`; guide §2/§6,
gui-api, updates §3, push-notifications.
2026-12-23 — hosted services: a device's TURN server and push gateway moved out of the settings and the
keyring into `services.toml` (`orchestrator/hosting`, `runtime.hosting`, Settings → Services); guide §2/§7, gui-api, updates §3,
`docs/modules/headless/plan.md` §9.2, push-notifications §2.4, identity and design-constraints standards, architecture.
2026-12-23 — push phases 4–6: read state shared between a user's devices, away detection and the
handover to their phones (`orchestrator/push/PhoneHandover`, `routing/own`), and `Presence.unwakeableAccounts` with its
line in a DM. Guide, GUI API, delivery and design-constraints standards, architecture and roadmap updated.
2026-12-23 — push phase 3: a wake runs an expedited job, off-screen runs end when the node is idle
(`runtime.activity`, `IdleTimer`), minSdk 31 (architecture, tech-stack, background-work, guide §8, `docs/modules/mobile/`).
2026-12-23 — push redesign phase 2, sending wakes (`docs/modules/mobile/push-notifications.md`): `PushWakes`
on the candidate loop, `outbox.push_wake`, targets that name a Firebase project instead of a gateway, late gateway
answers with the `UNAVAILABLE` NACK, WebPush to public addresses only (OkHttp on the desktop), VAPID and the import file
gone; guide §2/§6/§7, gui-api, global events, updates §3, design-constraints, delivery, architecture, tech-stack.
2026-12-23 — `master` (headless relays, updates, network policy) merged into `mobile`, phase 0 of the
push redesign: one `SetDeviceServices` (kind 11, as released in v0.4.0) with `IceServer` (1) and `PushGateway` (2),
`device_push_targets` in migration 9, `DeviceServicesPublisher` the list's only publisher
(`docs/modules/mobile/push-notifications.md`, `docs/modules/global events.md`, `docs/modules/headless/plan.md` §9.3).
2026-12-21 — push redesigned (`docs/modules/mobile/push-notifications.md` rewritten; design only, no code):
wakes retried across providers on the shared candidate loop, providers interchangeable per Firebase project, VAPID and
the import file removed, expedited jobs without a notification, read state shared between own devices, away detection
and handover, and the rule that an invented value is not a constant. The standards change with the code. `plan.md` and
the roadmap point to it. It holds a decision log with the owner's own words (Owner or Agreed), walkthroughs
as acceptance cases, and phases 0–6 with their files, traps and tests. Two standards from it (owner decision): the core
exposes the state it has and the GUI decides how to show it (`gui-boundary.md`), and a value on the wire has a reader
that acts on it (`envelope.md`).
2026-12-21 — push P9's docs done (`docs/modules/mobile/push-notifications.md`, Phase P9 Status): the
docs now match the push code. `docs/guide.md` §6 (a push wake is latency only and never a delivery path), §7 (the
gateway's keyring slots; tokens and endpoints never printed) and §8; `docs/modules/global events.md` (the wire shape of
`SetDeviceServices` kind 9 with entry kind 2 reserved for `IceServer`, `SetPushTarget` kind 10, `PushWake`);
architecture (push services as external integrations), vision, roadmap and `docs/modules/mobile/plan.md` (Phase J shares
its nights with P9's battery comparison; the stale "No Google Play Services" note fixed). New section in the
`design-constraints.md` standard, as P9's plan asked: push gateways are optional and run by members, with the
FCM/UnifiedPush trade-off; `documentation.md`'s not-done list updated. The P9 Status holds the owner's runbook (log
lines to time each hop, no new code), the result tables, the values the numbers decide and the Stage 2 inputs. The
real-phone matrix and the Stage 2 decision are the owner's.
2026-12-21 — pragmatic review cleanup (whole worktree): `ChatController`/`ThreadsController` share
`MessageWindowSession` and `MessageWindowScrollEffects`; `FcmClientConfig` is the one public Firebase config
(`FcmGatewayPublicConfig` deleted, `FcmBridgeConfig` only at the `:androidApp` seam); `PublishResult`/`JoinResult`/
`MarkResult` folded into `Outcome`; `PushWakeUrgency`/`PushWakeMarker` one core definition; push gateway lookup,
gate and publish guard unified (`PushGatewayGate`); one push send-result/HTTP-status mapper; GUI controllers share
`BusyGuard` and outcome actions; Android status derived properties, typed bootstrap import outcome, connector
`FailedReason`, one `Base64Url` helper, shared invite actions, core `RoomDetails.rings`, `PushTarget.gatewayDeviceId`
and a single persisted registration DTO conversion. Docs updated to match.
2026-12-20 — push P8 done (`docs/modules/mobile/push-notifications.md`, Phase P8 Status): the
desktop's Settings → Network → Push gateway (`PushGatewayPane`/`PushGatewayController`: status, Firebase setup form
with the four identifiers from `google-services.json` and the service-account key pasted or picked, checked before
it is sent and kept in the keyring, VAPID-only, Remove Firebase and Turn off after a confirmation), and the Android
push rows under Notifications → Push (`PushWakeRows`, an `expect` composable: status, method in the play build,
gateway and UnifiedPush app pickers, the battery exemption; `PushWakeSettings.of` decides what shows), gated on
`Capabilities.pushGateway`/`pushNotifications`. A picked distributor forgets its decline, and coming back to the
screen rechecks the distributors (`AndroidPushManager`). Architecture, roadmap, `docs/guide.md`,
`docs/modules/mobile/plan.md`, `docs/modules/gui/05-settings.md`, `docs/modules/gui/08-feature-readiness.md`. Seeing the screens is left to
the owner.
2026-12-20 — push P7 done (`docs/modules/mobile/push-notifications.md`, Phase P7 Status):
`BackgroundMode.PUSH` is a new install's default (a saved mode is kept) and the only mode that registers for push
(`UiPreferences.activePush()`); a push wake opens a 3-minute window, held by `NodeService` or, when Android refuses
it a background start, an expedited `PushWakeWorker` with a network; holds wait for a ringing call; `NodeService` is
sticky only in always-on; an idle process ends itself when the push gateway's Firebase project changed.
`BackgroundRunner` is host-tested through `BackgroundNode`/`BackgroundPlatform` ports (architecture, tech-stack,
vision, roadmap, `docs/guide.md`, `docs/modules/mobile/plan.md`). The device walkthrough, the fallback cadence and the wake
window length are left to the owner.
2026-12-20 — push P6 done (`docs/modules/mobile/push-notifications.md`, Phase P6 Status): `:androidApp`
has `play` (firebase-messaging 26.0.3, no Google Services plugin, `FirebaseInitProvider` removed) and `foss`
flavors, both with the UnifiedPush connector 3.3.6; `:androidApp:checkFossDependencies` (in `check`, both Android
workflows) fails if foss carries Google services; release APKs are `YapYap-<ver>-<flavor>-<abi>.apk`.
`YapYapApplication` is abstract (each flavor's `FlavorApplication` supplies the FCM bridge); `AndroidPushManager`
keeps the push target in step with the gateways and `UiPreferences.push`; wakes reach a logging hook
(`BackgroundRunner.onPushWake`) until P7. Tech-stack, architecture, `docs/modules/mobile/plan.md` build notes. Wake delivery
on a phone and FCM installation IDs (registration tokens are deprecated) are open for the owner. Two standards from
P6 (owner decision): the foss flavor carries no Google services (`release-build.md`), and an interface `:androidApp`
implements takes plain values (`gui-boundary.md`).
2026-12-19 — push P5 done (`docs/modules/mobile/push-notifications.md`, Phase P5 Status, with the
headless gateway setup flow): `OrchestratorRuntime.push` (`PushService`: `gateways`, `localTarget`,
`localGatewayStatus`; idempotent target registration refused as `TargetNotFound`/`TargetNotEligible` for a device
offering no gateway of that kind; FCM/VAPID-only gateway setup and disable), `orchestrator/push` (the gateway setup
writing the keyring and publishing only the push-gateway entry of the device's services, and `PushGatewayBootstrap`
applying `push-gateway-import.toml` at start in every node mode, then reconciling with the keyring),
`Router.pushGateway` (stats and credential reload) and the public `PushGatewayFailure` (GUI API and boundary
whitelists; `docs/modules/gui-api.md`, `docs/guide.md` §2, architecture). No headless launcher exists yet.
2026-12-19 — push P4 done (`docs/modules/mobile/push-notifications.md`, Phase P4 Status): `routing/push`
holds the sender's `PushWakeDispatcher` (skips a device with an open link, coalesces per device and urgency, sends a
`PushWake` to the target's gateway or posts a gateway-less UnifiedPush endpoint) and the gateway's `PushGatewayService`
(forwards only for active devices whose target names it, coalesces, caps sends in flight, suppresses refused targets);
the orchestrator asks for a wake with `wakeOnOffline` on `sendMessage`/`sendPresence` (text messages to other accounts,
a ringing call start); wiring builds the HTTP client and implements the keyring port (`docs/guide.md` §2 Router,
architecture). The delivery standard now says its "sends never open connections" rule covers outbox entries:
fire-and-forget SYSTEM packets (ping, log-off, push wake) take an open link or let Tor dial on demand, and typing and
call presence go only over an open link (owner decision; `docs/guide.md` §6).
2026-12-19 — push P3 done (`docs/modules/mobile/push-notifications.md`, Phase P3 Status): `transport/push`
holds the FCM HTTP v1 sender (RS256 assertion, cached access token, one retry on 401) and the WebPush sender (RFC 8291
`aes128gcm`, VAPID ES256), with a closed `PushSendResult` that carries no token or endpoint; core gains ktor-client
and kotlinx-serialization-json (tech-stack, architecture, `docs/guide.md` §2). The layering standard now allows
kotlinx.serialization for Google's JSON in `transport/push`, never on YapYap's wire.
2026-12-19 — push P2 done (`docs/modules/mobile/push-notifications.md`, Phase P2 Status): the global fold
folds `SetDeviceServices`/`SetPushTarget` (author device is the subject, latest valid wins, a ban clears both), the
commit writes `device_services`/`device_push_targets` and emits `DeviceServicesChanged`/`PushTargetChanged`, and
`DeviceDirectory`/`IdentityReader` read them (`docs/modules/global events.md` §7); the events standard no longer lists a
local-only `push_token`.
2026-12-19 — push P1 done (`docs/modules/mobile/push-notifications.md`, Phase P1 Status): global events
`SetDeviceServices` (9) and `SetPushTarget` (10), SYSTEM `PushWake` (9), the push gateway's two `KeySlot`s and the
`device_services`/`device_push_targets` tables (migration 8; `docs/guide.md` §4 ownership, `docs/modules/global events.md`
event table); on-phone JVM tests need sqlite-jdbc's glibc native (`docs/modules/mobile/plan.md` ground rules). New
architecture standard in `data-types.md` (owner decision): secrets and capabilities are never printed.
2026-12-19 — the Android debug build is `org.yapyap.debug` ("YapYap Debug") and installs
beside the release `org.yapyap`; building and debugging on the phone itself (Termux + proot, aarch64 aapt2
override, Wireless debugging to `127.0.0.1`) recorded in `docs/modules/mobile/plan.md` ground rules (tech-stack updated).
2026-12-18 — push P0 Android spike done (`docs/modules/mobile/push-notifications.md`, Spike Findings);
new frontend standard `background-work.md` (background-started WorkManager work that needs the network declares
`NetworkType.CONNECTED`); the push plan's gateway event generalized to `SetDeviceServices` (push gateways now, ICE
servers later).
2026-12-18 — desktop release build: ProGuard re-enabled (`composeApp/proguard-rules.pro`), curated
jlink runtime and native-resource trimming (Linux RPM ~320 MB → ~86 MB); docs and release-build standard updated.
2026-12-18 — friends and DMs implemented (`docs/modules/friends/friends.md`, plan phases F1–F7): vision
and roadmap summaries; `docs/modules/room events.md` §13 holds the `DIRECT` exceptions.
2026-12-18 — mobile Phase H done: owner set the four GitHub release secrets, CI built the signed APKs and the app
installs fine; master merged into mobile with tag-driven release versioning (`v<major>.<minor>.<patch>` passed as
`-PappVersion` by both release workflows; `appVersion` local fallback) and icon/test fixes.
2026-12-18 — mobile Android finish Phases C–G and the post-merge cleanup implemented: string escapes and
notification bursts, speaking ring without a detector, invite QR and CameraX/ZXing scanning, self-managed Telecom
account; review cleanups M1–M3/L1–L8, spaces touch/reorder, touch targets and call-audio ownership
(`docs/modules/av/design.md` §8.3, tech-stack). A whole-work re-review then confined Telecom state/calls to the main looper
with ordered hold handling, queued permission requests, locked call-audio routing and disabled move items while busy.
`core:connectedAndroidDeviceTest` passed 18/18 on `tablet_test` API 31 and the Compact emulator walkthrough was
recorded in `docs/modules/mobile/plan.md`. **All mobile docs were consolidated into `docs/modules/mobile/plan.md`; old
`android-finish.md`, `follow-ups.md` and `pragmatic-review.md` were removed.**
2026-12-16 — the mobile follow-ups after the merge (now in `docs/modules/mobile/plan.md`); `SignalHeader` ends in an optional
`WireExtensions` block.
2026-12-16 — master (spaces) merged into the mobile branch: the spaces GUI on the phone layout
(dialogs on `YapModal`, `NavPanel` and the account picker sized by the width class, spaces in the Compact drawer).
2026-12-14 — the Tor gaps found in mobile finish Phases A and B backlogged (roadmap technical
debt: a send waiting on a dial, a dead stream kept as the session link, a stale onion descriptor).
2026-12-14 — mobile finish Phase B: WebRTC signals name their session, so a peer's restart no
longer leaves a half-open link (roadmap debt item closed; webrtc-health §1, transport, envelope-redesign).
2026-12-14 — mobile finish Phase A: an unanswered WebRTC offer fails its session (roadmap debt
item closed).
2026-12-14 — standard from mobile plan phase 9: release builds (keep rules for classes loaded by
name, checked on a release build).
2026-12-14 — mobile plan phase 9: the Android release build (tech-stack, roadmap, vision).
2026-12-14 — standards from mobile plan phase 8: apostrophes in Compose strings (resources),
Android transceivers read through `withTransceivers` (transport).
2026-12-14 — mobile plan phase 8: voice calls on Android (vision, roadmap, architecture).
2026-12-14 — the state standard: system-screen results through a process-level bridge.
2026-12-14 — mobile plan phase 7: files on Android (vision, roadmap). 2026-12-13 — mobile phases
1–6 spec review: the vision and roadmap summaries caught up; the
responsive standard names the dialogs that stay cards (add members became a `YapModal`). Mobile plan phase 6: touch
and the soft keyboard (roadmap, vision; the `%%` strings debt closed); frontend standards for input-dependent behaviour (responsive), action menus as popup or sheet
(components) and the single `%` (resources). Phase 5: navigationevent-compose for back (tech-stack); frontend standards
for back handling and tap-swallowing layers (components) and width classes with YapModal (responsive). Phase 4: the
background mode (always on or periodic, WorkManager in tech-stack, the workers in architecture); phones opt out of
relaying (vision, roadmap); per-device-type defaults in `wiring/runtimeDefaultsFor` (config and limits). Phase 3:
`YapYapApplication` owns the session and builds the factory, so `:androidApp` depends on `:composeApp` only (GUI
boundary, tech-stack); the node service and Android resources in `composeApp` (architecture). Phase 2: the core runs on
Android (SQLCipher for Android, `jvmCommonMain`, device tests); `FileAppLogger` (logging); platform naming and the
per-platform factory constructor (composition root)
2026-12-11 — coding-style standard gains "No extension functions on types we control" (owner
decision after spaces Module B)
