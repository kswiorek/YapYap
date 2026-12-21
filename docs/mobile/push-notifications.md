# Push notifications and proper process management

Status updated 2026-12-21 (architecture revised 2026-12-18: user-run Stateless Blind Push Gateways + UnifiedPush
fallback; step-by-step plan ready for fresh contexts). **P0 spike done 2026-12-18** (see
[Spike Findings](#spike-findings-p0-2026-12-18)); **P1 done 2026-12-19** (wire types, keyring slots, schema; see its
[Status](#phase-p1--protocol-wire-types-keyslot-and-sqldelight-schema)); **P2 done 2026-12-19** (fold, commit, read
views; see its [Status](#phase-p2--global-fold-identity-projection-and-read-views)); **P3 done 2026-12-19** (FCM and
WebPush senders; see its [Status](#phase-p3--core-http-push-clients-fcmclient--webpushclient)); **P4 done 2026-12-19**
(router wake dispatcher and push gateway; see its
[Status](#phase-p4--router-push-engine-pushwakedispatcher--pushgatewayservice)); **P5 done 2026-12-19** (runtime
`PushService`, gateway setup and the headless import bootstrap; see its
[Status](#phase-p5--runtime-api-pushservice--headless-gateway-bootstrap)); **P6 done 2026-12-20** (`play`/`foss`
flavors, cold-start Firebase, the FCM and UnifiedPush services and `AndroidPushManager`; on-device wake delivery is
left to the owner; see its [Status](#phase-p6--android-playfoss-flavors-cold-start-fcm-init--unifiedpush-receiver));
**P7 done 2026-12-20** (the push background mode, wake windows held by `NodeService` or an expedited worker, a
non-sticky service outside always-on; the device walkthrough is left to the owner; see its
[Status](#phase-p7--android-process-management-backgroundmodepush--wake-hold)); **P8 done 2026-12-20** (the desktop's
push gateway pane and the Android push rows; seeing them is left to the owner; see its
[Status](#phase-p8--gui-settings-gateway-management--mobile-push-controls)); **P9's docs done 2026-12-21**, and its
real-phone matrix and Stage 2 decision are the owner's, run from the runbook in its
[Status](#phase-p9--real-phone-verification-stage-2-decision--docs). The gateway announcement
was generalized on 2026-12-18 into `SetDeviceServices`, one global event that lists everything a device offers the
network (Settled Decision 3). Item 1 of [`plan.md`](plan.md).

Session-start prompt (paste with `N` filled in, e.g. `P0`..`P9`):

> Work on Phase P<N> of `docs/mobile/push-notifications.md`. Read its Architecture, Decisions, Ground rules, and Phase
> P<N> first. Follow `AGENTS.md` and `.maister/docs/INDEX.md`, read the standards named by the phase, keep all
> governance tests green, and update the phase status/notes in `docs/mobile/push-notifications.md` when done.

**Goal.** Stop relying on an always-running Android foreground service keeping Tor (and WebRTC) alive. Instead:

1. **User-run Stateless Blind Push Gateways (primary Android path, APNs-ready for iOS later):** any user running an
   always-on YapYap node (headless Raspberry Pi, VPS, or desktop) may enable the push-gateway role with their own
   Firebase project, keeping the service-account private key strictly local in that node's OS keyring (never on the
   chain, never shared with members). On the global chain it advertises only the 4 public Firebase client identifiers,
   as a push-gateway entry in the services its device offers (`SetDeviceServices`).
   Multiple users in one network can run independent gateways with separate keys; each phone picks one gateway and
   publishes its push target. Senders send hop-signed `SystemPayload.PushWake` packets over Tor to the target phone's
   chosen gateway, which validates network membership and forwards a high-priority wake to FCM.
2. **UnifiedPush fallback (GrapheneOS / de-Googled Android / F-Droid):** phones without Google Play Services (or users
   who prefer not to use FCM) register with any installed UnifiedPush distributor (`ntfy`, `NextPush`, `Sunup`,
   `gCompat-UP`, etc.) and publish a WebPush endpoint (`RFC 8030` / `RFC 8291`). Senders deliver encrypted wakes either
   directly (VAPID-optional distributors like `ntfy`/`NextPush`, zero gateway needed) or via a network gateway that
   holds a self-generated local VAPID keypair (for `VAPID_REQUIRED` distributors like `Sunup` and to hide sender IPs).
3. **Proper process management:** in `PUSH` mode nothing keeps the process resident (`NodeService` runs only during a
   wake sync window or active call, never `START_STICKY`, no boot start). A slow periodic sync stays as fallback;
   `ALWAYS_ON` becomes opt-in.

**Reference:** `docs/push notification diagram.mmd` (early sketch; superseded by this document).

---

## Research & Architecture Notes (2026-12-18)

### Why per-network keys distributed to members were rejected

- **Google Cloud / Firebase ToS & abuse risk:** FCM's keyless legacy API ended July 2024; HTTP v1 requires OAuth2 tokens
  minted from a service-account private key. Under Google APIs / Google Cloud / Firebase terms, a service-account
  private key is a server-side secret that must stay confidential and never be embedded in or distributed to end-user
  clients. Having dozens of residential member IPs mint OAuth2 tokens from one key risks automated compromise detection
  and suspension of the owner's Google account.
- **Public client config vs. private key:** Google explicitly treats the 4 Firebase client config fields (`projectId`,
  `applicationId`, `apiKey`, `gcmSenderId`) as **public identifiers**, not secrets. Firebase also allows multiple
  separate Firebase projects to register the same Android package name (`org.yapyap`) as long as SHA-1 signing
  fingerprints are not bound across projects (pure FCM does not require SHA-1). Keeping the service-account key strictly
  local on the gateway node and advertising only the 4 public client identifiers is ToS-compliant and eliminates key
  distribution. The debug build is a separate package, `org.yapyap.debug`, which installs beside the release app
  (`docs/mobile/plan.md`, Build and versions). For FCM wakes it needs its own Android app registered under that
  package in the network's Firebase project, with its own `applicationId`. Open: whether a network's published
  client config carries that second `applicationId` or only the release one.
- **iOS (APNs) reality — honest caveat:** Apple binds APNs `.p8` Auth Keys to the **Apple Developer Team ID + Bundle ID**
  that signed the `.ipa` (requiring a $99/yr Apple Developer membership). Therefore:
  - On **Android (FCM)**, any user can create a free Spark Firebase project, run their own gateway, and advertise it in
    the network without rebuilding the APK.
  - On **iOS (APNs, deferred to Phases 10–13)**, a third-party user can only run their own APNs gateway if they also
    compile and sign their own iOS binary under their own Team ID & Bundle ID; for an official App Store / TestFlight
    `org.yapyap` binary, only the app publisher's gateway can hold the APNs `.p8` key. The polymorphic `PushTarget`
    vocabulary supports adding `APNs` and `ExternalGateway` later without re-architecting.
- **Cold-start Firebase initialization on Android:** omitting `google-services.json` requires stripping
  `FirebaseInitProvider` (`tools:node="remove"`) and initializing the default `FirebaseApp` synchronously in
  `YapYapApplication.onCreate()` from a lightweight cached plain JSON file (never waiting on SQLCipher/Tor boot) so an
  FCM wake into a dead process never hits `IllegalStateException` before `FirebaseMessagingService.onMessageReceived()`.
  Using the `[DEFAULT]` `FirebaseApp` ensures `onNewToken()` fires reliably (named non-default apps do not trigger
  `onNewToken()`).
- **Android 12+ wake & UnifiedPush nuances:**
  - A **high-priority FCM data message** grants a brief background foreground-service start exemption (and expedited
    WorkManager exemption). FCM deprioritizes high-priority messages that do not lead to user-visible notifications —
    so push **only** user-visible messages and ringing calls (never receipts, pings, sync, global events, typing,
    reactions, or silent edits).
  - A **UnifiedPush broadcast** from an external distributor does not carry Android's FCM exemption to `org.yapyap`.
    The connector (3.x) ships `RaiseToForegroundService`. A distributor running a foreground service binds it for 5 s,
    and on API 36 that let a cold `org.yapyap` start its foreground service without a battery exemption (ntfy 1.25.2
    and Sunup 1.3.3). On API 31 ntfy did not bind it and the start was refused (P0). So a UnifiedPush wake **tries**
    the foreground service and, on `ForegroundServiceStartNotAllowedException`, enqueues an **expedited `WorkManager`**
    request (`OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST`) with a `CONNECTED` network constraint; without the
    constraint it has no network in Doze (P0).
  - **UnifiedPush VAPID (`RFC 8292`) & encryption (`RFC 8291`):** modern UnifiedPush uses WebPush `aes128gcm`
    encryption. In P0, Sunup / Mozilla autopush did **not** reply `VAPID_REQUIRED` to a registration without VAPID. It
    returned an unauthenticated `v1` endpoint. Registering with a P-256 VAPID public key returns a `v2` endpoint that
    then requires the ES256 VAPID JWT. A YapYap push gateway still generates a local P-256 VAPID keypair (no external
    account needed) and advertises its public key in its push-gateway entry, for VAPID endpoints, sender-IP hiding and any
    distributor that does require it. Distributors without VAPID (`ntfy`, `NextPush`, Sunup `v1`) also work directly
    peer to peer, with no gateway in the network.

---

## Settled Decisions

1. **In-mesh Stateless Blind Push Gateways (no open HTTP ports, no external auth server):** push gateways are ordinary
   YapYap nodes (headless relays or always-on desktops) that opt in locally. Senders reach them with hop-signed
   `SystemPayload.PushWake` envelopes over Tor — inheriting Tor anonymity (senders never expose their IPs to Google) and
   network-membership authentication (banned/unknown senders are dropped at the firewall; internet strangers cannot spam
   gateway quota).
2. **Secrets stay strictly local in the gateway's OS keyring:** `KeySlot.PushGatewayFcmServiceAccount` (Firebase
   service-account JSON) and `KeySlot.PushGatewayVapidPrivate` (PKCS#8 EC P-256 key) never enter SQLite, `userSettings.toml`,
   or the global chain.
3. **Device-scoped chain announcements (same trust model as `SetSignedPreKey`):**
   - `GlobalEventPayload.SetDeviceServices` (kind 9): the author device publishes the whole list of services it offers
     the network, `services: List<DeviceService>`. A push gateway is one kind of service; a STUN/TURN server is
     another, so the network has one event kind for both rather than one per service.
     - The variants form a closed set, like `PushTarget`:
       - `PushGateway(fcm: FcmClientConfig?, vapidPublicKey)`, the push gateway's public `FcmClientConfig` and/or
         VAPID public key.
       - `IceServer(urls, username, credential)` for STUN/TURN. Its kind is reserved now, but the variant is added
         with the WebRTC work that reads it, not by this plan. WebRTC then uses the published ICE servers plus the
         built-in Google STUN fallback ([`plan.md`](plan.md) Phase K decides the STUN defaults).
       - `Unknown(kind, bytes)`, so older nodes pass newer kinds through unchanged.
     - One fold rule: the latest event from a device wins and replaces its whole list. An entry left out is withdrawn,
       and an empty list withdraws everything. A removed or banned device's services are cleared.
     - Several devices in one network may each offer an independent gateway.
     - Everything in an entry is readable by every member. A gateway's entry holds only public identifiers. A TURN
       credential would be shared with the whole network by design. A secret, such as the FCM service-account key or
       the VAPID private key, never goes into an entry.
   - `GlobalEventPayload.SetPushTarget` (kind 10) stays its own event, because a push target is something a device
     uses, not something it offers. The author device publishes (or clears) its `PushTarget`: `Fcm` names one chosen
     `gatewayDeviceId` plus a token; `UnifiedPush` carries a WebPush endpoint, `p256dh`, `auth` and an optional
     `gatewayDeviceId`.
   - Gateway authorization check: on receiving `PushWake(targetDeviceId, urgency)`, the gateway looks up
     `targetDeviceId`'s committed `PushTarget` from its own `DeviceDirectory` and forwards **only** if the target is
     `ACTIVE` and names **this** gateway device. Senders never supply raw FCM tokens in `PushWake`.
4. **Push is strictly a latency optimization (`delivery.md`):** a lost, throttled, or offline gateway never causes
   message loss; pull sync and periodic fallback still deliver.
5. **Layering contract (`layering.md`):** the router never inspects `DagPayload` contents to guess user visibility. The
   orchestrator passes a `wake: Boolean` hint on `MessageCarrier.sendMessage` (true only for user-visible room messages)
   and `CallCarrier.sendPresence` (true only for active ringing/join broadcasts).
6. **Two Android build flavors (`:androidApp` only — KMP libraries stay flavor-free):**
   - `play`: bundles `firebase-messaging` **and** `org.unifiedpush.android:connector` (supports both FCM via network
     gateway and UnifiedPush).
   - `foss`: bundles **only** `org.unifiedpush.android:connector` (100% FOSS / F-Droid / GrapheneOS without Play
     Services).
7. **Stage 1 wake-only first; Stage 2 sealed 4 KB envelope after real-phone timings:** Stage 1 sends an opaque wake
   marker (`{"v":"1","u":"m"|"c"}`) and boots the node to sync. `SystemPayload.PushWake` reserves an optional bounded
   `sealedPayload` field (`<= 4096` bytes) so Stage 2 (carrying an E2EE envelope inside the push to notify without
   booting Tor — useful for UnifiedPush/GrapheneOS, fast Android previews, and mandatory later for iOS) adds no wire
   break.
8. **Background modes:** `PUSH` (push + periodic fallback; default when push is configured), `PERIODIC` (default
   otherwise), `ALWAYS_ON` (opt-in). Existing saved user preferences are preserved on upgrade.

---

## Ground Rules for Every Phase

- Read `.maister/docs/INDEX.md` and the specific standard files listed in the phase before writing code.
- Respect all governance gates:
  - `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`
  - `ArchitectureTest` (layer imports + `queryOwners`), `PublicApiSurfaceTest` (`explicitApi()` whitelist),
    `GuiApiBoundaryTest` (scans `composeApp/src` and `androidApp/src`), `checkComposeStringValues`.
- Hand-written codecs in `protocol` (`ByteReader`/`ByteWriter`, never `kotlinx.serialization` on the wire).
- Interface + `Default*` pairs; data-only types grouped into `[Concern]Types.kt`; no extension functions on owned types;
  no star imports.
- Hand-written `Fake*`/`Noop*`/`Recording*` test doubles (no mockito/mockk); `method_state_expectation` test names.
- Never invent magic timeouts/limits — document measured timings or put local mechanics in `RouterConfig` outside
  `wiring/Settings.kt` `FIELDS` (`architecture/config-and-limits.md`).
- Release builds: any new reflectively/name-loaded class gets a commented R8 keep rule in `androidApp/proguard-rules.pro`
  and is verified on `:androidApp:assemblePlayRelease` and `:androidApp:assembleFossRelease` (`global/release-build.md`).
- Do **not** make owner-decided choices (Play/F-Droid policy, Firebase test credentials, real-phone runs) autonomously.

---

## Phase Checklist

- [x] **P0** — Android spike (runtime Firebase without `google-services.json`, FGS exemption, UnifiedPush `ntfy`/`Sunup`)
  — done 2026-12-18, see [Spike Findings](#spike-findings-p0-2026-12-18)
- [x] **P1** — Protocol wire types (`SetDeviceServices`, `SetPushTarget`, `PushWake`), `KeySlot`, SQLDelight schema & migration
  — done 2026-12-19, see its Status
- [x] **P2** — Global fold, identity projection, `DeviceDirectory` & `IdentityReader` views
  — done 2026-12-19, see its Status
- [x] **P3** — Core HTTP push clients (`FcmClient` HTTP v1 + `WebPushClient` RFC 8291/VAPID)
  — done 2026-12-19, see its Status
- [x] **P4** — Router push engine (`PushWakeDispatcher` + `PushGatewayService` + `SystemInboundHandler` hook)
  — done 2026-12-19, see its Status
- [x] **P5** — Runtime API (`PushService`), `OrchestratorRuntime` wiring & headless relay CLI/config bootstrap
  — done 2026-12-19, see its Status
- [x] **P6** — Android `play`/`foss` flavors, cold-start Firebase init, `YapFirebaseMessagingService` & UnifiedPush receiver
  — done 2026-12-20, see its Status (wake delivery on a device still to be seen by the owner)
- [x] **P7** — Android process management (`BackgroundMode.PUSH`, wake sync hold, non-sticky `NodeService`, `BootReceiver`)
  — done 2026-12-20, see its Status (the device walkthrough is the owner's)
- [x] **P8** — GUI settings (Gateway setup/status on desktop; Push mode, gateway picker & UnifiedPush on Android)
  — done 2026-12-20, see its Status (seeing the screens is the owner's)
- [ ] **P9** — Real-phone verification (Xiaomi + GrapheneOS), battery & Stage 2 decision, documentation updates
  — docs done 2026-12-21, see its Status (the real-phone matrix and the Stage 2 decision are the owner's)

---

## Spike Findings (P0, 2026-12-18)

**Setup.** Throwaway code in a detached git worktree outside the repository (deleted afterwards; nothing committed):
a `SpikeApplication` subclass, an FCM service, a UnifiedPush `PushService`, three wake services (`shortService`,
`dataSync`, `specialUse`), an expedited worker and an adb control receiver. Two JVM scripts used only the Java 25
standard library: FCM HTTP v1 (an RS256 assertion exchanged at `token_uri`) and RFC 8291 `aes128gcm` plus RFC 8292
ES256 VAPID. Owner's throwaway Firebase project `yapyap-push` (Android app `org.yapyap`). Libraries
`firebase-messaging` 26.0.3 and `org.unifiedpush.android:connector` 3.3.6. Distributors from F-Droid: ntfy 1.25.2
and Sunup 1.3.3 (Mozilla autopush), both battery-exempt as their own setup asks. AVDs `yapyap_phone` (API 36 Google APIs
x86_64, Play services 25.26.35) and `push_api31` (API 31 Google APIs x86_64, Play services 22.50.14). **YapYap was
never battery-exempt** and its background mode was `PERIODIC`. A "cold" run means the process was gone (`am kill` of an
idle process: no stopped state). Latencies are host send to callback, corrected for the emulator clock
(−1264 ms on API 36, −775 ms on API 31).

### FCM (questions in step 2)

| Question | Answer (evidence) |
|---|---|
| Runtime init without `google-services.json` | Works. `FirebaseInitProvider` is removed with `tools:node="remove"`; the merged manifest has no provider and the APK has no `google_app_id`. `FirebaseApp.initializeApp(context, FirebaseOptions)` from a cached JSON in `noBackupFilesDir`, in `Application.onCreate()`, takes 10–19 ms. With no cached config the app runs and Firebase is simply not initialized. `onNewToken` fired for `[DEFAULT]` 2.6 s after the first init (token 142 chars); later `getToken` is served from cache in 0–2 ms. Same on API 31. |
| HIGH data-only v1 send | Works: OAuth2 exchange about 200 ms, send 140–170 ms (`200 OK`). Delivered with `priority=HIGH`, `originalPriority=HIGH`. Host send to `onMessageReceived`: about 170 ms warm, 450–480 ms cold, about 460 ms cold in deep Doze with the screen off (API 31 and 36). A NORMAL message in deep Doze was held until Doze ended (about 21 s in the test). |
| Cold start | No crash and no `IllegalStateException`. Process start to `onCreate` is 170–250 ms, Firebase init 10–19 ms, and `onMessageReceived` runs 210–290 ms after process start. |
| FGS start from `onMessageReceived` (no battery exemption) | `specialUse`, `dataSync` and `shortService` were all accepted on API 36: screen on, deep Doze with the screen off, and the `rare` and `restricted` standby buckets. On API 31 all were accepted with the screen on and in deep Doze. Control: the same start from a plain broadcast threw `ForegroundServiceStartNotAllowedException` on both APIs. A process in the foreground service has network in Doze (Tor published its onion). |
| `shortService` vs `specialUse` | **`specialUse` (the existing `NodeService`), settled.** `shortService` exists only from API 34 (minSdk is 28) and gets `onTimeout` after about 3 min, and it gains nothing because `specialUse` starts under the same exemption. `dataSync` has a 6 h per 24 h budget from API 35 and does not describe a node. |
| Switching projects at runtime | **Restart the process.** Calling `delete()` and then `initializeApp` with a project not yet used in that process works (a dummy project's token fails cleanly with `IOException: FCM Registration failed!`). Switching back to a project already initialized in that process fails with `IllegalStateException: There are multiple DataStores active for the same file: …/FirebaseHeartBeat…`, because the heartbeat DataStore outlives `delete()`. Delivery to the old token still works. Across process restarts, real then dummy then real works, returns the same token, and messages arrive. |
| Force-stopped app | FCM accepts the message, but GMS logs `broadcast intent callback: result=CANCELLED` and the app is not started. The message is **not** redelivered at the next launch. A push cannot wake a force-stopped app (check MIUI swipe-kill in P9). |

### UnifiedPush (questions in step 3)

| Question | Answer (evidence) |
|---|---|
| Connector 3.3.6 API | `MessagingReceiver` is **deprecated**. The app extends `PushService` (non-exported, action `org.unifiedpush.android.connector.PUSH_EVENT`) and the library's own exported receiver forwards events to it. The connector generates the WebPush keys (`PushEndpoint.pubKeySet`: `p256dh` as 87 base64url chars, `auth` as 22) and decrypts RFC 8291 itself (Tink). The `vapid` argument of `register` is the 87-char base64url uncompressed P-256 point. The library ships `RaiseToForegroundService`, which a distributor binds to lift the app to foreground for 5 s. |
| ntfy with `vapid = null` | Works. The endpoint `https://ntfy.sh/up…?up=1` arrived about 15 ms after `register`. The JVM `aes128gcm` POST got `200`, with `decrypted=true` on the device. Delivery took about 500 ms warm and 730–800 ms cold, of which the POST round trip is about 440 ms. |
| Sunup `VAPID_REQUIRED` | **Not observed.** With `vapid = null` Sunup registers and returns an autopush `wpush/v1` endpoint that accepts an unauthenticated POST (`201`). With a VAPID key it returns a `wpush/v2` endpoint: a POST without VAPID gets `401`, errno 109 "Missing VAPID public key", and an ES256 `Authorization: vapid t=…, k=…` gets `201` and is delivered. A superseded `v1` endpoint still delivered after the re-registration. |
| FGS start from `PushService.onMessage` (no battery exemption, cold) | **API 36: allowed** for both ntfy and Sunup, screen on and in deep Doze. Allow code `PROC_STATE_FGS`: the distributor, itself running a foreground service, had bound `RaiseToForegroundService` (service client `io.heckel.ntfy` or `org.unifiedpush.distributor.sunup`). **API 31: refused** (`ForegroundServiceStartNotAllowedException`). ntfy did not bind the raise service and the process stayed cached (state 19). |
| Expedited work from `onMessage` | Enqueued without an exception and started 9–19 ms later (API 36 and 31). **In deep Doze it needs a network constraint.** Without one the uid was `blocked=DOZE\|APP_BACKGROUND, effective=DOZE`: Tor bootstrapped inside the distributor's 5 s raise window, then never published (two runs, 18 s and 45 s holds). With `setRequiredNetworkType(CONNECTED)` it showed `effective=NONE` and reached Online at +6.7 s. WorkManager reruns an interrupted request, so the worker must be idempotent. |
| Distributor not battery-exempt | On the emulator, ntfy (not exempt) in forced deep Doze still delivered at once, because its own foreground service keeps the socket. Real phones are for P9. |

### Wake to sync timings (emulator, Tor state cached, from the wake callback)

| Run | Node `Running` | Tor 100% | Onion descriptor up | Online (self-dial) | Message ingested |
|---|---|---|---|---|---|
| FCM, specialUse, screen on | 1.35 s | 3.07 s | 5.96 s | > 11.4 s (hold ended) | — |
| FCM, specialUse, screen on | 1.38 s | 2.62 s | 4.83 s | 8.51 s | — |
| FCM, specialUse, deep Doze | 1.33 s | 2.58 s | 4.76 s | 8.47 s | — |
| ntfy, expedited work, screen on | 1.34 s | 2.62 s | 4.69 s | 7.0 s | — |
| ntfy, specialUse, deep Doze | 1.35 s | 3.03 s | — | 15.8 s | — |
| Sunup, specialUse, deep Doze | 1.41 s | 2.62 s | 4.78 s | 7.52 s | — |
| ntfy, work + `CONNECTED`, deep Doze | 1.31 s | 2.53 s | 4.79 s | 6.65 s | — |
| **End to end**: FCM, screen on, peer sent while offline | 1.39 s | 3.08 s | 4.83 s | — | **6.39 s** |
| **End to end**: FCM, deep Doze, peer sent while offline | 1.34 s | 2.62 s | 4.74 s | — | **4.90 s** |

The end-to-end runs used a second emulator (API 31) as a peer in the same network, with a message request room. The
message arrives when the woken node's own outbound Tor session to the sender connects (+4.6 s in the Doze run) and
the sender's outbox, accelerated by `OUTBOX_ONLINE_DUE_SET`, flushes over it. That does not wait for our own
descriptor. From the sender's tap to ingestion took about 8.5 s, including 1.6 s before the wake was sent.

### What this changes in later phases

- **P6:** implement the receiver as `PushService`, not `MessagingReceiver`. Keep the `VAPID_REQUIRED` retry
  defensively; no distributor tested requires it. A gateway change (Firebase project switch) writes the new cached
  config and restarts the process; it never re-initializes in process.
- **P7:** the FCM wake starts `NodeService` (`specialUse`) directly. The UnifiedPush wake **tries** `NodeService`
  first and falls back to an expedited `PushWakeWorker` on `ForegroundServiceStartNotAllowedException`. A battery
  exemption check is not the test: spec-compliant distributors grant the start on API 34+ even without it, and older
  APIs refuse it. `PushWakeWorker` sets `NetworkType.CONNECTED`. The wake window comes from the table above: a message
  is in about 5–6.5 s, and the self-dial can take up to 16 s.
- **P9:** force-stop (and any OEM kill that force-stops) drops wakes. FCM deprioritization (`priority` vs
  `originalPriority` over a day) cannot be seen in a spike.

---

## Detailed Phase Plan

### Phase P0 — Spike (throwaway; Android + emulator / real phone)

**Status: done 2026-12-18** on emulators (API 36 and API 31). The results are in
[Spike Findings](#spike-findings-p0-2026-12-18); the spike code was discarded.

**Goal.** Confirm every Android OS assumption on real binaries before writing production code, and record measured
numbers here.

**Depends on:** Owner providing a throwaway Spark Firebase project (4 public client config values + scoped
`roles/firebasecloudmessaging.admin` service-account JSON) for testing.

**Read first:** `docs/mobile/plan.md` (Ground rules: emulator/adb commands), `androidApp/build.gradle.kts`,
`androidApp/src/main/AndroidManifest.xml`, `composeApp/src/androidMain/kotlin/org/yapyap/NodeService.kt`.

**Work:**
1. In a throwaway branch/spike (never committed to main), strip `FirebaseInitProvider` with `tools:node="remove"`, add
   `firebase-messaging` with **no** `google-services.json` and **no** compile-time `google_app_id` string resource, and
   call `FirebaseApp.initializeApp(context, options)` in `Application.onCreate()`.
2. Confirm:
   - `FirebaseMessaging.getInstance().token` succeeds and returns a valid token.
   - A JVM test script minting an RS256 OAuth2 token from the service-account JSON sends a **high-priority data-only**
     FCM HTTP v1 message (`android.priority = "HIGH"`, no `notification` block).
   - After force-stopping or killing (`am kill`) the app process (**cold start**), `Application.onCreate()` initializes
     Firebase in time and `FirebaseMessagingService.onMessageReceived()` runs without crashing.
   - Starting a foreground service (`shortService` vs existing `specialUse` `NodeService`) from `onMessageReceived()`
     succeeds on API 31+ (and API 34+ if available) under the FCM high-priority exemption without battery exemption.
   - Switching Firebase projects at runtime (`FirebaseApp.getInstance().delete()` + re-`initializeApp` with second
     config) works cleanly — or document if a process restart is needed on gateway switch.
3. Install a UnifiedPush distributor (`ntfy` and `Sunup`) on an emulator (or GrapheneOS device if available), register
   via `org.unifiedpush.android:connector:3.3.6`, confirm:
   - `ntfy` registration works with `vapid = null` and delivers an RFC 8291 POST from a JVM script.
   - `Sunup` returns `VAPID_REQUIRED` when `vapid = null`, and succeeds when given a self-generated P-256 VAPID public
     key + ES256 VAPID JWT.
   - Enqueueing an expedited `OneTimeWorkRequest` from `MessagingReceiver.onMessage()` runs reliably without throwing
     `ForegroundServiceStartNotAllowedException`.
4. Record measured timings (FCM wake latency, Tor cached-state boot-to-sync time, `shortService` vs `specialUse`
   verdict, project-switch verdict) in a `## Spike Findings` section in this file, then discard throwaway spike code.

**Exit criteria:** Every question in steps 2–3 answered with recorded evidence; `shortService` vs `specialUse` settled;
clean working tree apart from findings recorded in this file.

---

### Phase P1 — Protocol wire types, `KeySlot`, and SQLDelight schema

**Status: done 2026-12-19.** What landed, and where it differs from the plan below:

- **Wire types.**
  - `protocol/envelopes/PushTypes.kt`: `FcmClientConfig`, `PushTarget` (`Fcm`, `UnifiedPush`, `Unknown`) with
    `PushTargetKind`, and `PushWakeUrgency`. `DeviceServiceTypes.kt`: `DeviceService` (`PushGateway`, `Unknown`)
    with `DeviceServiceKind`.
  - Global kinds `SET_DEVICE_SERVICES(9)` and `SET_PUSH_TARGET(10)`; SYSTEM kind `PUSH_WAKE(9)`. The SYSTEM
    observability profile gains `targetDeviceId`, `urgency` and `sealedPayload`, all routing-visible.
  - `docs/global events.md` (event table) and `docs/envelope-redesign.md` §4 (SYSTEM row) list them.
- **Additions to the plan.**
  - The `PushGateway` body ends in an optional `WireExtensions` block (`unknownExtensions`). A field added later is
    then a new tag that older nodes keep, not a new kind. One example is a second `applicationId` for
    `org.yapyap.debug`, the open question in the research notes.
  - A push target is framed like a device service entry: its kind byte, then a length-prefixed body.
    `MAX_PUSH_TARGET_BYTES = 8192` bounds the body; either known kind fits at its field bounds.
  - Decode bounds chosen: `MAX_DEVICE_SERVICES = 32` (one entry per kind) and `MAX_DEVICE_SERVICE_BYTES = 4096`.
  - Each `Unknown` refuses a known kind byte. `PushTarget.toString` leaves out the token, the endpoint and the keys,
    since whoever holds them can push to the device.
- **Behaviour until later phases.**
  - The global fold stores both new events `VERIFIED` with no effect. It replays every node on each run, so P2's
    fold picks up any already stored.
  - `SystemInboundHandler` drops a `PushWake` (`LogEvent.PUSH_WAKE_DROPPED`); P4 adds the gateway.
  - Nothing publishes the events yet: the publish helpers come in P2.
- **Keyring.** `KeySlot.PushGatewayFcmServiceAccount` and `KeySlot.PushGatewayVapidPrivate`, both in
  `KeySlot.wellKnown`, so `deleteAll` (reset) removes them.
- **Schema.** `device_services` and `device_push_targets` in `Identity.sq`, migration `8.sqm` (schema version 9),
  and a row in `docs/guide.md` §4.
  - Queries for P2's store: `putDeviceService`, `deleteDeviceServicesForDevice`, `selectDeviceServicesForDevice`,
    `selectActiveDeviceServices` (banned devices left out), `putDevicePushTarget`, `deleteDevicePushTarget` and
    `selectDevicePushTarget`. Nothing calls them yet.
- **Tests.**
  - `PushTypesCodecTest` covers round trips (each gateway shape, an empty list, every target shape, clearing).
  - It also checks that an unknown service beside a gateway, an unknown target kind and gateway extensions come
    back byte for byte.
  - Refused: two entries of one kind (known or unknown), a gateway with neither field, a bad VAPID point, blank or
    over-bound fields, counts and bodies, and bad endpoints and keys.
  - `SystemEnvelopeCodecTest` covers `PushWake`, `GlobalEventPayloadCodecTest` runs its extension tests over the
    new kinds, `DefaultKeyStoreIntegrationTest` covers the reset, and `DatabaseInitializerJvmTest` covers the
    upgrade from version 8 (`foreign_key_check` passes, the device foreign key holds).
- **Verification** (2026-12-19, gate run on the phone, `docs/mobile/plan.md` ground rules):
  - Passed: `core:jvmTest` 2750/2750, `core:testAndroidHostTest` 2181/2181 and `composeApp:testAndroidHostTest`
    584/584. `ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest`, `checkComposeStringValues` and
    `androidApp` lint also passed.
  - Not passing there, for reasons of the environment, not this change:
    - `composeApp:jvmTest`: 85 of 884 fail, all from AWT having no display (`HeadlessException` in Compose
      string resources, then missing toasts and timeouts). P1 changes nothing in `composeApp`.
    - `:core:verifyCommonMainYapYapDatabaseMigration` cannot load SQLite there. Instead, migration 8's tables
      were compared with `Identity.sq`'s through the plugin's own driver: same columns, keys and foreign keys.
  - Both are still to run on a desktop or CI.

**Goal.** Define the hand-written wire types, keyring slots, and database tables for device services (push gateways
first), push targets, and push wake packets.

**Depends on:** P0 (only for confirming field shapes if needed; code has zero Android dependency).

**Read first:**
- `.maister/docs/standards/architecture/layering.md`
- `.maister/docs/standards/architecture/data-ownership.md`
- `.maister/docs/standards/architecture/data-types.md`
- `.maister/docs/standards/backend/persistence.md`
- `.maister/docs/standards/testing/governance-tests.md`
- `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/GlobalEventPayload.kt`
- `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/SystemPayload.kt`
- `core/src/commonMain/kotlin/org/yapyap/crypto/keys/KeySlot.kt`
- `core/src/commonMain/sqldelight/org/yapyap/persistence/Identity.sq`

**Work:**
1. **Protocol vocabulary (`core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/PushTypes.kt`):**
   - `FcmClientConfig(projectId: String, applicationId: String, apiKey: String, gcmSenderId: String)` with fail-fast
     `require()` non-blank and bounded length checks (protocol constants, e.g. `MAX_PUSH_CONFIG_FIELD_BYTES = 256`).
   - `PushTarget` sealed interface with `PushTargetKind` (`FCM(1)`, `UNIFIED_PUSH(2)`):
     - `PushTarget.Fcm(gatewayDeviceId: PeerId, token: String)` (`token` non-blank, `<= MAX_PUSH_TOKEN_BYTES = 4096`).
     - `PushTarget.UnifiedPush(endpointUrl: String, p256dhPublicKey: ByteArray, authSecret: ByteArray, gatewayDeviceId: PeerId? = null)`
       (`endpointUrl` starts with `https://`, `<= MAX_PUSH_ENDPOINT_BYTES = 2048`; `p256dhPublicKey.size == 65` with
       `0x04` prefix; `authSecret.size == 16`).
     - `PushTarget.Unknown(kindWire: Byte, bytes: ByteArray)` so older nodes round-trip newer target kinds without
       failing decode.
   - `PushWakeUrgency` enum (`MESSAGE(1)`, `CALL(2)`).
   - Hand-written `ByteReader`/`ByteWriter` encode/decode helpers with `MAX_PUSH_SEALED_PAYLOAD_BYTES = 4096`.
   - **Device services (`protocol/envelopes/DeviceServiceTypes.kt`):** the `DeviceService` sealed interface with
     `DeviceServiceKind`:
     - The only kind this plan adds is `PUSH_GATEWAY(1)`. Kind 2 is reserved for `IceServer` (STUN/TURN), which the
       WebRTC work adds with its reader, so a kind-2 entry decodes as `Unknown` until then. The enum gets no
       placeholder value.
     - `DeviceService.PushGateway(fcm: FcmClientConfig?, vapidPublicKey: ByteArray?)`. It `require()`s at least one of
       the two, because a gateway is withdrawn by leaving its entry out of the list. `vapidPublicKey` is null or a
       65-byte uncompressed P-256 point.
     - `DeviceService.Unknown(kindWire: Byte, bytes: ByteArray)` is produced only by decode and encodes back unchanged.
     - Encoding: a count, then each entry as its kind byte and a length-prefixed body, so a decoder skips a kind it
       does not know and keeps its bytes. Decode refuses two entries of one kind, known or not. It bounds the count and
       each body by protocol constants (`MAX_DEVICE_SERVICES`, `MAX_DEVICE_SERVICE_BYTES`).
2. **Global event kinds (`GlobalEventPayload.kt`):**
   - `GlobalEventKind.SET_DEVICE_SERVICES(9)` → `GlobalEventPayload.SetDeviceServices(services: List<DeviceService>, unknownExtensions: List<WireExtension> = emptyList())`
     (the device's whole list; an empty list withdraws everything it offered).
   - `GlobalEventKind.SET_PUSH_TARGET(10)` → `GlobalEventPayload.SetPushTarget(target: PushTarget?, unknownExtensions: List<WireExtension> = emptyList())`
     (null clears the device's push target).
   - Wire both into `GlobalEventPayload.decode` and trailing `WireExtensions`.
3. **System payload (`SystemPayload.kt`):**
   - `SystemEnvelopeKind.PUSH_WAKE(9)` → `SystemPayload.PushWake(targetDeviceId: PeerId, urgency: PushWakeUrgency, sealedPayload: ByteArray? = null)`.
   - Wire into `SystemPayload.decode` with `MAX_PUSH_SEALED_PAYLOAD_BYTES` bound check.
4. **Keyring slots (`KeySlot.kt`):**
   - Add `KeySlot.PushGatewayFcmServiceAccount("push:yapyap:gateway:fcm:service_account")` and
     `KeySlot.PushGatewayVapidPrivate("push:yapyap:gateway:vapid:private")`.
   - Include both in `KeySlot.wellKnown` so `resetApp()` wipes them cleanly.
5. **SQLDelight schema & migration (`Identity.sq` + next `<N>.sqm`):**
   - Add tables owned by `orchestrator.identity` (in `Identity.sq`, keeping `ArchitectureTest.queryOwners["identityQueries"]` intact):
     - `device_services` (`device_id TEXT AS PeerId NOT NULL REFERENCES devices(device_id)`, `kind INTEGER NOT NULL`,
       `body BLOB NOT NULL`, `PRIMARY KEY (device_id, kind)`). It holds one row per service a device offers. `body` is
       the entry's wire encoding, which the store decodes into `DeviceService`; the generated class never leaves the
       store. One table rather than one per kind, so a later kind (ICE servers) needs no schema change.
     - `device_push_targets` (`device_id TEXT AS PeerId PRIMARY KEY REFERENCES devices(device_id)`, `target_kind INTEGER NOT NULL`,
       `gateway_device_id TEXT AS PeerId`, `token_or_endpoint TEXT NOT NULL`, `p256dh_pub_key BLOB`, `auth_secret BLOB`)
   - Add targeted CRUD queries in `Identity.sq` and a numbered SQLDelight migration file (FKs off + `foreign_key_check`).

**Tests & verification:**
- Codec round-trip and malformed/over-bound negative tests for `SetDeviceServices`, `SetPushTarget`,
  `PushTarget.Unknown` and `PushWake`.
- `SetDeviceServices` cases: an empty list; a `DeviceService.Unknown` entry beside a push gateway round-trips byte for
  byte; two entries of one kind are refused; a `PushGateway` with neither field is refused.
- Migration test verifying upgrade from previous schema version passes `PRAGMA foreign_key_check`.
- Run `./gradlew -PenableAndroid=true :core:jvmTest :core:testAndroidHostTest`.

**Exit criteria:** All new wire types, keyring slots, and schema/migration compile and pass tests; `ArchitectureTest`
and `PublicApiSurfaceTest` green.

---

### Phase P2 — Global fold, identity projection, and read views

**Status: done 2026-12-19.** What landed, and where it differs from the plan below:

- **Fold** (`GlobalFold.kt`). `FoldDevice` gains `servicesNodeId` and `pushTargetNodeId`: the last valid
  `SetDeviceServices` and `SetPushTarget` in canonical order, tracked apart.
  - Both have `SetSignedPreKey`'s rules without its signature over a key. The author device is the subject and must
    be ACTIVE in shadow state, and the ban cut voids them first (after the ban, or backdated outside its ancestry).
  - A banned device, or a device of a removed account, leaves the fold output, so it has neither.
  - An unknown author stays PENDING, like any node.
- **Decided here: an unknown target kind wins.** A `SetPushTarget` carrying `PushTarget.Unknown` is VERIFIED (never
  UNSUPPORTED, so nothing after it waits) and becomes the device's latest. It is committed as no target. The device
  moved to a target this version cannot use, and keeping its older token would wake a registration it replaced.
- **Commit** (`GlobalEventProjector.kt`).
  - `IdentityWriter.setDeviceServices` writes known kinds only; the first fold after an upgrade commits the rest.
    `IdentityWriter.setDevicePushTarget` deletes the row when the target is null.
  - Both are written when the defining node moves, and always for a device that was absent from the last commit, so
    the boot fold rewrites them all.
  - `tombstoneDevice` deletes both in its own transaction: a banned device offers nothing and is never woken.
  - The commit emits `IdentityStateChange.DeviceServicesChanged` and `PushTargetChanged(deviceId)`, a ban included;
    the boot baseline stays silent.
  - The plan's "existing projector transaction" does not exist: every commit write, these included, is its own
    transaction.
- **Publish helpers.** `publishSetDeviceServices(services)` and `publishSetPushTarget(target)`, the latter with null
  to clear. Both refuse an `Unknown` entry or target before appending anything. Nothing calls them yet (P5).
- **Read views.**
  - `DeviceDirectory.getPushTarget`; `IdentityReader.getActiveDeviceServices` and `getPushTarget`. The planned
    `DeviceDirectory.getPushGateway` was removed in the standards review (2026-12-21): nothing outside tests read it,
    since routing needs only the target and the orchestrator reads every device's services.
  - The orchestrator's read is `getPushTarget`, not the plan's `getPushTargetForDevice`. One store implements both
    views, and reads they share keep one name (`getDeviceStatus`, `getAccountIdForDevice`).
  - `selectActiveDeviceServices` gained an `ORDER BY`, so each device's list comes in kind order. No schema change,
    so no migration.
- **Docs.**
  - `docs/global events.md` §7 gains "Device services and push targets follow the fold", and its `stateChanges`
    list gains the new changes.
  - Its merge rule, and `.maister/docs/standards/backend/events.md`, no longer list a local-only `push_token`. No
    such column ever existed, and the push target is chain-derived.
- **Tests.**
  - `GlobalFoldDeviceServicesTest` (11) and `GlobalFoldPushTargetTest` (10):
    - the latest event wins, and a concurrent pair resolves by canonical order (swapping the order swaps the
      winner);
    - withdrawal and clearing;
    - an unknown target kind is VERIFIED without holding back later events;
    - services and target are tracked apart, and an SPK rotation keeps the services node;
    - an unknown author stays PENDING;
    - events of a banned device, after the ban or backdated, and account removal.
  - `DefaultGlobalEventProjectorTest` (+11):
    - commits and change events;
    - an empty list and an unknown-only list both withdraw the gateway;
    - an unknown kind beside a gateway commits only the gateway;
    - an unknown target kind leaves no target;
    - publish refuses unknown kinds and appends nothing;
    - a ban clears both and emits both changes;
    - a reboot commits them silently.
  - `DefaultIdentityStoreDeviceServicesJvmTest` (13) covers the SQL store: round trips, replace, withdraw, refusals,
    a device without a row, banned devices left out, and the tombstone.
  - The doubles that implement `DeviceDirectory` read no push target, and the `GlobalEventProjector` doubles follow
    each one's style. `InMemoryIdentityStore` models the tables. The dynamics fuzzer ran unchanged.
- **Verification** (2026-12-19, gate run on the phone, `docs/mobile/plan.md` ground rules):
  - Passed: `core:jvmTest` 2795/2795, `core:testAndroidHostTest` 2213/2213 and `composeApp:testAndroidHostTest`
    584/584. `ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest`, `checkComposeStringValues` and
    `androidApp` lint also passed.
  - Not passing there, as in P1 and for the same reasons:
    - `composeApp:jvmTest`: the same 85 of 884 fail, from AWT having no display. P2 changes nothing in
      `composeApp`.
    - `:core:verifyCommonMainYapYapDatabaseMigration` cannot load SQLite there. P2 changes no schema.
  - Both are still to run on a desktop or CI.

**Goal.** Fold `SetDeviceServices` and `SetPushTarget` deterministically in the global control plane, commit them in
`IdentityStore`, and expose read-only views to routing and orchestrator.

**Depends on:** P1.

**Read first:**
- `.maister/docs/standards/backend/events.md`
- `.maister/docs/standards/architecture/data-ownership.md`
- `.maister/docs/standards/testing/governance-tests.md`
- `docs/global events.md`
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/fold/global/` (fold + projector + commit files)
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/identity/IdentityStore.kt`
- `core/src/commonMain/kotlin/org/yapyap/routing/router/RoutingTypes.kt` (`DeviceDirectory`)

**Work:**
1. **Global fold (`orchestrator/fold/global/`):**
   - Mirror `SetSignedPreKey`'s exact authorization and seal rules for both `SetDeviceServices` and `SetPushTarget`:
     - Author device is the subject (no target field).
     - Valid iff the author device is `ACTIVE` and unsealed at that fold position.
     - The last valid event in canonical order per device wins.
       - `SetDeviceServices` replaces the device's whole service list. An entry left out is withdrawn, and an empty
         list withdraws everything.
       - Entries of a kind this version does not know are not committed. The fold re-reads every node on each fold,
         so the first re-fold after an upgrade commits them.
       - `SetPushTarget(null)` clears its push target. `PushTarget.Unknown` is stored as ignored/unsupported without
         breaking the chainable graph.
     - If a device (or its account) is later removed/banned, its projected services and push target are cleared in
       shadow state so banned devices can neither offer gateways nor receive wakes.
   - Add `IdentityStateChange.DeviceServicesChanged` and `IdentityStateChange.PushTargetChanged` (or include in existing
     projector state changes) so UI and Android push manager react live.
2. **Projector commit (`IdentityWriter` / `DefaultIdentityStore`):**
   - Merge-commit `device_services` and `device_push_targets` inside the existing projector transaction without
     clobbering local-only columns (`events.md`: fold commit is a merge).
   - Add `publishSetDeviceServices(services)` and `publishSetPushTarget(...)` helpers on `GlobalEventProjector` (same
     pattern as `SetSignedPreKey` / `UpdateAccountMetadata`).
3. **Read views:**
   - Extend `DeviceDirectory` (`routing/router/RoutingTypes.kt`):
     - `suspend fun getPushTarget(deviceId: PeerId): PushTarget?`
     - `suspend fun getPushGateway(deviceId: PeerId): DeviceService.PushGateway?` (the device's push-gateway entry,
       if it offers one)
   - Extend `IdentityReader` (`orchestrator/identity/`):
     - `suspend fun getActiveDeviceServices(): Map<PeerId, List<DeviceService>>` (every `ACTIVE` device's committed
       services; `PushService.gateways` filters them to push gateways, and the later WebRTC reader to ICE servers)
     - `suspend fun getPushTargetForDevice(deviceId: PeerId): PushTarget?`

**Tests & verification:**
- Unit tests covering:
  - canonical-order tiebreak (concurrent updates);
  - a newer `SetDeviceServices` without the gateway entry withdraws it;
  - an empty list withdraws all;
  - an unknown entry kind is skipped while the known ones commit;
  - clearing a push target;
  - a banned device's services and target are cleared;
  - a sealed/backdated event by a banned device is ignored;
  - an unauthorized/unresolvable author stays `PENDING`.
- Re-run the existing global-fold dynamics fuzzer tests unchanged to confirm zero regressions.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest`.

**Exit criteria:** Fold deterministically projects device services and push targets; read views wired; all global-fold + governance
tests green.

---

### Phase P3 — Core HTTP push clients (`FcmClient` + `WebPushClient`)

**Status: done 2026-12-19.** What landed, and where it differs from the plan below:

- **Package** `transport/push`, which imports only `protocol`.
  - The crypto is cryptography-kotlin used directly, since transport may not import the `crypto` layer.
  - `FcmClient`/`DefaultFcmClient` and `WebPushClient`/`DefaultWebPushClient` are the senders.
  - `FcmServiceAccount`, `VapidKeyPair`, `WebPushEncryption`, `PushWakeMarker`, `PushJwt` and `PushHttp` support
    them. `PushHttp` holds `expect fun pushHttpClient()`: the Java engine on the desktop, OkHttp on Android, Darwin
    on iOS.
  - The vocabulary is in `PushTransportTypes.kt`.
- **Result vocabulary** (`PushSendResult`):
  - `Delivered`, `TokenUnregistered`, `AuthFailed`, `QuotaExceeded`, `Rejected(statusCode, detail)` and
    `TransientFailure(statusCode?, detail)`. A send never throws for an HTTP or network failure.
  - **`InvalidConfig` was dropped.** The clients take parsed credentials, so they never meet an unusable config.
  - `FcmServiceAccount.parse` refuses an unusable key file with an `IllegalArgumentException` that names the field.
    That covers a missing or blank field, a `type` other than `service_account`, a non-https `token_uri` and a key
    that does not decode. P5's `InvalidServiceAccountJson` comes from this.
  - **`Rejected` was added** for a 4xx that is neither a token verdict nor an auth verdict (FCM `INVALID_ARGUMENT`,
    WebPush 400 or 413). P4 then doesn't retry it as transient.
  - **FCM `SENDER_ID_MISMATCH` (403) is `TokenUnregistered`.** The token belongs to another Firebase project, and this
    gateway can't push to it until the phone registers again.
  - `TransientFailure.statusCode` is null when no answer came back.
- **FCM** (`DefaultFcmClient`).
  - **Assertion:** an RS256 JWT with `iss`, `scope`, `aud = token_uri`, `iat` and `exp = iat + 1 h` (Google's
    maximum). It is exchanged at `token_uri` for an access token.
  - **Token cache:** the access token is kept in memory, under a `Mutex`, for the parsed account in use.
  - **No "~5 min" refresh margin** (deviation). The token's lifetime is measured from just before its exchange, so
    it never outlives Google's own expiry. A token that expires in flight gets a 401: FCM refusing a token drops it,
    and the wake gets one fresh token and one more try. A second 401 is `AuthFailed`, and that token is dropped too.
    A margin would have been an invented number.
  - **Message:** `android.priority = HIGH`, `android.ttl` from the caller, `data = {"v":"1","u":"m"|"c"}`, and no
    `notification` block.
  - **The TTL is a parameter,** bounded to FCM's 0..28 days. P4 sets the value per urgency as a `RouterConfig` local
    mechanic; the plan's 60 s and 3600 s were only examples.
  - **Stage 1 only:** there is no `"p"` field. If P9 decides on Stage 2, it adds the sealed payload to both senders.
- **WebPush** (`DefaultWebPushClient`, `WebPushEncryption`).
  - **Encryption:** RFC 8291 `aes128gcm` as one record, with `rs = 4096` and no padding. 4096 is the RFC's example and
    the payload size every push service accepts, so the plaintext is bounded to 3993 bytes.
  - **Plaintext:** the same marker JSON as FCM's data, `{"v":"1","u":"m"}`, with string values as in Settled
    Decision 7. The plan's P3 text had `"v":1`.
  - **Headers:** `Content-Encoding: aes128gcm`, `TTL` from the caller, and `Urgency: high`.
  - **VAPID (RFC 8292):** an ES256 JWT with `aud` (the endpoint's origin, with the port only when it is not the
    default), `exp = now + 12 h` and `sub = mailto:push@yapyap.invalid`, sent as `Authorization: vapid t=…, k=…`.
  - **Status map:**
    - 2xx is `Delivered`. Autopush answers 201, ntfy 200.
    - 404 and 410 are `TokenUnregistered`.
    - 401 and 403 are `AuthFailed`.
    - 429 is `QuotaExceeded`.
    - Any other 4xx is `Rejected`, and anything else is `TransientFailure`.
    - An endpoint Ktor cannot parse is `TokenUnregistered`.
  - **Key pair for P5:** `VapidKeyPair.generate`, `encodePrivateKey` (PKCS#8 DER, the form
    `KeySlot.PushGatewayVapidPrivate` stores) and `decodePrivateKey`, which derives the public key.
  - **No `decryptWebPushAes128Gcm` in main code** (deviation). P0 found that the UnifiedPush connector decrypts on
    the phone itself, so only tests need decryption. It is a test fixture in `PushTestFixtures.kt`, checked against
    RFC 8291 Appendix A.
- **Secrets are never printed** (`data-types.md`).
  - A result carries no token, endpoint or response body.
  - An FCM detail is only an upper-case error code. A network failure's detail is the exception's class, since
    Ktor's messages quote the URL.
  - The parsers' messages never quote their input. kotlinx.serialization's own message does, so it is replaced.
  - `FcmServiceAccount` prints only its project and account, and `VapidKeyPair` only a prefix of its public key.
- **Left for P4.**
  - Nothing constructs the clients or calls `pushHttpClient()` yet. Wiring builds them and closes the client in P4.
  - **Every send needs a time bound from P4.** The clients set no HTTP timeout, and the Java engine has none by
    default. A token mint also runs under the lock, so that concurrent wakes share one. P4 bounds each send with a
    `RouterConfig` local mechanic rather than P3 inventing a timeout.
  - No R8 keep rules: nothing is loaded by name. The engines are explicit, the JSON is read as trees, and there are
    no `@Serializable` classes. The release-build check comes once Android reaches this code (P4 wiring, P6
    flavors).
- **Dependencies** (`core/build.gradle.kts`):
  - commonMain: `ktor-client-core` and `kotlinx-serialization-json`.
  - One engine per platform: Java on the JVM, OkHttp on Android, Darwin on iOS.
  - commonTest: `ktor-client-mock`.
- **Docs.**
  - `docs/guide.md` §2 (Transports): the push senders are not session transports.
  - `.maister/docs/standards/architecture/layering.md`: kotlinx.serialization is now also for Google's JSON in
    `transport/push`, never on YapYap's wire.
  - `tech-stack.md` and `architecture.md`.
- **Tests:** 54, offline on Ktor's `MockEngine`.
  - `WebPushEncryptionTest` (7):
    - RFC 8291 Appendix A, byte for byte;
    - random round trips, each with a fresh salt and sender key;
    - the header fields;
    - the largest plaintext fills exactly 4096 bytes;
    - refusals.
    - Changing the key-info label made three of them fail.
  - `WebPushClientTest` (11):
    - the headers and the decrypted body, and the call marker with its TTL;
    - the VAPID claims and signature, and the port in the audience;
    - the status map;
    - a network failure reported without the endpoint.
  - `FcmClientTest` (22), against a fake Google token endpoint and FCM:
    - the assertion's claims and its RS256 signature;
    - token reuse, expiry, and a second account;
    - the 401 retry once, then `AuthFailed`, with both refused tokens dropped;
    - the token endpoint's refusal, rate limit, outage and malformed answer (nothing is cached);
    - the message JSON, and the TTL bounds;
    - the error map, with only codes as details;
    - a network failure reported without the token.
  - `FcmServiceAccountTest` (9) and `VapidKeyPairTest` (5).
  - The test RSA key is generated at run time, so no key or service-account file is committed.
- **Verification** (2026-12-19, gate run on the phone, `docs/mobile/plan.md` ground rules):
  - Passed: `core:jvmTest` 2849/2849, `core:testAndroidHostTest` 2267/2267 and `composeApp:testAndroidHostTest`
    584/584. `ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest`, `checkComposeStringValues` and
    `androidApp` lint also passed.
  - `core:compileAndroidMain` built the OkHttp engine file.
  - Not passing there, as in P1 and P2 and for the same reasons:
    - `composeApp:jvmTest`: the same 85 of 884 fail, from AWT having no display. P3 changes nothing in `composeApp`.
    - `:core:verifyCommonMainYapYapDatabaseMigration` cannot load SQLite there. P3 changes no schema.
  - Still to run on a desktop or CI: those two, and the iOS compile. iOS compilation is skipped on the Linux phone,
    so the Darwin engine file has not been compiled.

**Goal.** Implement dependency-light, multiplatform Ktor HTTP push senders in `:core` using `cryptography-core` (zero
Google Admin SDK, zero extra crypto libraries).

**Depends on:** P1.

**Read first:**
- `.maister/docs/standards/architecture/dependencies.md`
- `.maister/docs/standards/backend/structure.md`
- `.maister/docs/standards/global/error-handling.md`
- `.maister/docs/standards/global/vocabularies.md`
- `core/build.gradle.kts`
- `gradle/libs.versions.toml`

**Work:**
1. **Dependencies (`core/build.gradle.kts`):**
   - Add `libs.ktor.client.core` to `commonMain`, `libs.ktor.client.java` to `jvmMain`, `libs.ktor.client.okhttp` to
     `androidMain`, `libs.ktor.client.darwin` to `iosMain`, `libs.ktor.client.mock` to `commonTest`, and
     `libs.kotlinx.serialization.json` to `commonMain` (for Google OAuth2/FCM JSON payloads only — never on YapYap's
     wire!).
   - Provide an HTTP client factory via `Platform` or `expect fun` in `transport/push/` (check `composition-root.md`:
     since tests replace it with `MockEngine`, pass `HttpClient` or a `PushHttpClient` port from wiring/platform).
2. **Closed push result vocabulary (`transport/push/PushTransportTypes.kt`):**
   - `PushSendResult`: `Delivered`, `TokenUnregistered` (FCM 404 `UNREGISTERED`/`NOT_FOUND` or WebPush 404/410),
     `AuthFailed` (401/403), `QuotaExceeded` (429), `TransientFailure(statusCode, detail)`, `InvalidConfig(reason)`.
3. **`FcmClient` + `DefaultFcmClient` (`transport/push/`):**
   - Parses Google service-account JSON (`project_id`, `client_email`, `private_key` PEM, `token_uri`).
   - Mints RS256 JWT (`aud = token_uri`, `scope = https://www.googleapis.com/auth/firebase.messaging`, `exp = iat + 3600`)
     using `cryptography-core` (`RSA.PKCS1`).
   - Exchanges JWT at `token_uri` (`grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer`) and caches the bearer token
     in memory (guarded by `Mutex`, refreshed ~5 min before expiry; invalidated on 401).
   - POSTs to `https://fcm.googleapis.com/v1/projects/{projectId}/messages:send` with:
     - `message.token = targetToken`
     - `message.android.priority = "HIGH"`
     - `message.android.ttl = ...` (short TTL for calls, e.g. `60s`; moderate for messages, e.g. `3600s`)
     - `message.data = {"v": "1", "u": "m" | "c"}` (plus `"p": base64(sealedPayload)` if present in Stage 2).
   - Maps HTTP/FCM error codes cleanly into `PushSendResult`; never logs tokens or private keys.
4. **`WebPushClient` + `DefaultWebPushClient` (`transport/push/`):**
   - Encrypts the wake payload (`{"v":1,"u":"m"|"c"}` or Stage 2 sealed bytes) per **RFC 8291 (`Content-Encoding: aes128gcm`)**:
     ephemeral P-256 keypair, ECDH with receiver's `p256dh`, HKDF-SHA256 with `auth` secret, AES-128-GCM record framing.
   - When a VAPID private key is provided, signs an **RFC 8292** ES256 JWT (`aud = origin(endpointUrl)`, `exp <= 12h`,
     `sub = "mailto:push@yapyap.invalid"`) and attaches `Authorization: vapid t=<jwt>, k=<base64url(pubKey)>`.
   - Sets `TTL` and `Urgency: high` headers per RFC 8030; POSTs to `endpointUrl` and maps 201/404/410/429/5xx to
     `PushSendResult`.
   - Also provides a pure helper `generateVapidKeyPair()` and `decryptWebPushAes128Gcm(...)` (used both in round-trip
     tests and later by Android UnifiedPush receiver!).

**Tests & verification:**
- `FcmClientTest` with `ktor-client-mock`: JWT claims & signature check, OAuth2 token caching & refresh, 401 retry,
  `UNREGISTERED`/`NOT_FOUND` -> `TokenUnregistered`, 429 -> `QuotaExceeded`, malformed service account rejected.
- `WebPushClientTest` with `ktor-client-mock`: RFC 8291 encrypt-then-decrypt round-trip test (plus RFC 8291 Appendix A
  known test vector if practical), VAPID ES256 JWT verification, 404/410 -> `TokenUnregistered`, missing VAPID mode.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest`.

**Exit criteria:** Both clients work on JVM/Android/iOS common code with 100% offline mock-HTTP tests and clean
`ArchitectureTest` / `PublicApiSurfaceTest`.

---

### Phase P4 — Router push engine (`PushWakeDispatcher` + `PushGatewayService`)

**Status: done 2026-12-19.** What landed, and where it differs from the plan below:

- **Package** `routing/push`.
  - `PushWakeDispatcher`/`DefaultPushWakeDispatcher` is the sender side.
  - `PushGatewayService`/`DefaultPushGatewayService` is the gateway side.
  - `WakeCoalescer` holds the per-`(device, urgency)` windows, and `StalePushTargets` the targets a push service
    refused.
  - `PushGatewayStats` is in `PushRoutingTypes.kt`.
  - The port `routing/push/port/PushGatewayCredentialsProvider` reads the gateway's keys.
  - Both components are router services: `DefaultRouter` builds them, and each runs a mailbox loop (`runIn`) that
    launches one guarded child per send. `wake` and `onPushWake` only decide and enqueue, so they never hold up an
    outbox send, call presence or the inbound pipeline.
- **The wake hint** is `wakeOnOffline: Boolean = false` on `MessageCarrier.sendMessage` and `CallCarrier.sendPresence`.
  The orchestrator decides:
  - **Messages:** a text message wakes, with or without attachments (`DefaultMessagingService.sendText`). It wakes
    the devices of every member but our own account: a message we wrote needs no notification on our own phone.
    Reactions, pins, edits, deletes, history pushes, global events and space offers never wake.
  - **Calls:** only starting a call wakes, which is the first join in a room type that rings (`RINGING_ROOM_TYPES`:
    text channels and DMs). A voice channel never rings, so it never wakes. Joining a call already in progress, the
    presence refresh and `LEFT` never wake. When a call starts ringing, presence goes out twice: to the others with
    the wake, then to our own account without it.
  - The router asks the dispatcher for every device of each target account after the fan-out is queued
    (`OutboundMessenger`), or before the call presence fan-out (`CallPresenceService`). The dispatcher skips a device
    that has an open link.
- **`RouterConfig`** (local mechanics, outside the `FIELDS` of `wiring/Settings.kt`, each one `require`d > 0):
  - `pushWakeMessageCoalesce = 30 s` and `pushWakeCallCoalesce = 5 s` are the sender's windows.
  - `pushGatewayMessageCoalesce = 15 s` and `pushGatewayCallCoalesce = 3 s` are the gateway's windows. The plan's one
    `pushGatewayPerTargetCoalesce` with two values became two fields.
  - `pushGatewayMaxInFlight = 8` caps the gateway's concurrent sends, with a semaphore.
  - These are the plan's values. In P0, a woken emulator had the message 4.9–6.4 s after the wake, and was online
    in at most 15.8 s, so a 30 s message window covers a wake and its sync. P9 tunes them on a real phone.
- **TTLs** (`RouterConfig.pushWakeTtl(urgency)`), capped at `FCM_MAX_TTL`:
  - **A message wake lives as long as the message,** `binaryEnvelopeLifetime` (2 days). This replaces the example
    values from P3. A wake that outlives what it announces would wake the phone for nothing, and one that dies
    sooner would miss a phone that comes back online within the message's lifetime.
  - **A call wake lives `pushWakeCallTtl` = 45 s,** the call's ring window (`OrchestratorConfig.callRingWindow`).
    `ConfigInvariants` reports a call TTL longer than the ring window, since a later wake would ring for a call
    that has stopped ringing.
- **Every send is bounded by its coalescing window** (`withTimeoutOrNull`). This is the time bound P3 left for P4, and
  it is derived rather than invented: once the window is over, the next wake goes out anyway. A send cut off at the
  end of its window is logged as `PUSH_WAKE_FAILED` ("abandoned").
- **Sender** (`DefaultPushWakeDispatcher.dispatch`):
  - It does nothing for this device, for a device with an open link, or for a device without a push target.
    `PushTarget.Unknown` is skipped too.
  - FCM, and UnifiedPush with a gateway, send a `SystemPayload.PushWake` to the gateway. The gateway must be this
    device or an active device. When it is this device, the wake goes straight to the local `PushGatewayService`.
  - UnifiedPush without a gateway is posted straight to the endpoint, without VAPID. A `TokenUnregistered` endpoint
    is not posted again until the device publishes another target.
  - `SystemSender.sendPushWake` takes an open link, or Tor dials a stream, like a ping or a log-off. The delivery
    rule "sends never open connections" covers outbox entries, and a push wake is fire-and-forget SYSTEM traffic;
    `docs/guide.md` §6 and `.maister/docs/standards/protocol/delivery.md` now say so (owner decision). A gateway is
    an always-on node, so its link is usually open.
- **Gateway** (`DefaultPushGatewayService.onPushWake`). It drops the wake (`PUSH_WAKE_DROPPED`, with a reason) when:
  - the source is not an active device, or the target is not;
  - the target has no push target, or its target names another gateway or none (no open relay);
  - the target was refused before (`TokenUnregistered`) and has not published another since;
  - the target's `(device, urgency)` window is still open.
  - Otherwise the send is queued. An FCM target needs the service account. A UnifiedPush target needs the gateway's
    VAPID key, because the gateway signs every post it makes. Without the key the wake is dropped ("no FCM key" /
    "no VAPID key"), which is how "no credentials configured" turned out: the keys are read only when there is
    something to send.
  - `Delivered` counts in `stats.forwarded` (logged at debug as `PUSH_WAKE_SENT`). `TokenUnregistered` marks the
    target stale and is logged at info. Every other result is logged at warn. Each result other than `Delivered`
    becomes `stats.lastFailure` with its time.
  - `SystemInboundHandler` hands a `PushWake` to `pushGateway.onPushWake(source, wake)` and answers `Success`. SYSTEM
    traffic is never NACKed for a decision of the gateway's.
- **Stale targets live in memory** as `device → PushTarget`, compared as a whole target (deviation from a
  `(device, token)` key; it is the same rule). A restart forgets them, so after a restart one more wake goes to the
  dead token, and its answer marks the target stale again.
- **Credentials.**
  - The port returns the slots' raw bytes: the service account's JSON and the VAPID key's PKCS#8 DER. Routing may not
    import `crypto.store.KeyStore`, so wiring implements the port (`DefaultPushGatewayCredentialsProvider`).
  - Routing parses them (`FcmServiceAccount.parse`, `VapidKeyPair.decodePrivateKey`) and keeps a parse only once it
    succeeds. The FCM sender's access-token cache is keyed by the parsed account, so every wake reuses one token.
  - An empty or unusable slot is read again on the next wake. An unusable one is logged at error with the parser's
    message, which names a field and never the key.
- **Wiring** (`NodeGraph`) builds one `pushHttpClient()`, the two senders and the credentials provider for the router,
  and closes the HTTP client in `stop()`.
- **Tests** (hand-written doubles in `testfixtures/PushTestDoubles.kt`: `RecordingPushWakeDispatcher`,
  `RecordingPushGatewayService`, `RecordingFcmClient`, `RecordingWebPushClient`, `FakePushGatewayCredentials`):
  - `DefaultPushWakeDispatcherTest` (12, one through this device's own real gateway) and
    `DefaultPushGatewayServiceTest` (18) cover every bullet under "Tests & verification" below. They also cover the
    TTLs, credentials caching, the in-flight cap, abandonment at the window's end and the stats.
  - `SystemInboundPushWakeTest`, `RouterConfigPushTest`, `OutboundMessengerWakeTest` and two new
    `CallPresenceServiceTest` cases cover the router's side. `ConfigInvariantsTest` covers the call TTL rule.
  - `DefaultCallServiceTest` and `DefaultMessagingServiceTest` cover which sends wake.
  - `FakeIdentityResolverForRouter` gained `pushTargets`. There is no `RecordingSystemSender`: the dispatcher tests use
    a real `SystemSender` over `RecordingTorTransport` and decode the `PushWake` that went out.
- **Left for P5 and later.**
  - **P5:** the credentials are cached once parsed, so P5's gateway setup needs a reload (or a fresh router) when it
    replaces a key. P5 may also move the port's implementation next to the keyring code it adds. `stats` is a
    `StateFlow` on `PushGatewayService`, but nothing reaches it from the runtime yet; P5 exposes it.
  - **P6 or P9:** FCM keeps at most 100 pending non-collapsible messages per device. Past that it drops them all and
    calls `onDeletedMessages`. With 2-day message TTLs and a 30 s window, a phone offline for a long time could reach
    that. A `collapse_key` per urgency in `DefaultFcmClient` would keep only the latest one; decide with the
    real-phone measurements.
  - **Release build:** `:androidApp:assembleRelease` minifies with R8 and reports no missing classes now that the node
    builds the OkHttp push client at start. Whether a wake goes out from the minified app needs a run on a phone,
    which the owner does (P6 or P9).

**Goal.** Wire push wake triggers (sender side) and stateless blind wake forwarding (gateway side) inside `DefaultRouter`
without violating layer separation.

**Depends on:** P2, P3.

**Read first:**
- `.maister/docs/standards/architecture/layering.md`
- `.maister/docs/standards/architecture/config-and-limits.md`
- `.maister/docs/standards/protocol/delivery.md`
- `.maister/docs/standards/backend/concurrency.md`
- `core/src/commonMain/kotlin/org/yapyap/routing/router/DefaultRouter.kt`
- `core/src/commonMain/kotlin/org/yapyap/routing/router/RouterConfig.kt`
- `core/src/commonMain/kotlin/org/yapyap/routing/message/OutboundMessenger.kt`
- `core/src/commonMain/kotlin/org/yapyap/routing/call/CallPresenceService.kt`
- `core/src/commonMain/kotlin/org/yapyap/routing/outbound/SystemSender.kt`
- `core/src/commonMain/kotlin/org/yapyap/routing/inbound/SystemInboundHandler.kt`

**Work:**
1. **Layering-clean wake hint on router carriers:**
   - Add `wakeOnOffline: Boolean = false` parameter to `MessageCarrier.sendMessage(target, payload, wakeOnOffline)` (and
     `sendSpaceOffer` stays `false` unless user-visible). In the orchestrator (`DefaultMessagingService`), pass
     `wakeOnOffline = true` **only** for user-visible room messages (chat text/attachments) — never for global events,
     room history sync pushes, reactions, edits, or control traffic.
   - On `CallCarrier.sendPresence(targets, presence, wakeOnOffline: Boolean = false)`: pass `wakeOnOffline = true` when
     local user initiates/rings a call (`DefaultCallService`), never on periodic keepalive presence ticks.
2. **Router config (`RouterConfig.kt` — local mechanics, NOT in `Settings.kt` `FIELDS`):**
   - `pushWakeMessageCoalesce: Duration = 30.seconds` (tune after P0/P9 measurements)
   - `pushWakeCallCoalesce: Duration = 5.seconds`
   - `pushGatewayMaxInFlight: Int = 8`
   - `pushGatewayPerTargetCoalesce: Duration = 15.seconds` (message) / `3.seconds` (call)
   - Add `require()` checks in `RouterConfig.init`.
3. **Sender side (`routing/push/PushWakeDispatcher.kt` + `DefaultPushWakeDispatcher.kt`):**
   - Called from `OutboundMessenger` (when `wakeOnOffline == true`) and `CallPresenceService` (when `wakeOnOffline == true`).
   - For each target device of the recipient account (excluding local device):
     - Skip if `ctx.peerLinks.linksOf(target).isNotEmpty()` (already has an open Tor or WebRTC link).
     - Look up `ctx.devices.getPushTarget(target)`; skip if null or `PushTarget.Unknown`.
     - Check per-`(target, urgency)` coalescing timestamp under lock; skip if within window.
     - Dispatch asynchronously in router scope (guarded coroutine — never blocks outbox or call presence!):
       - `PushTarget.Fcm(gateway, _)`: if `gateway == ctx.localDeviceId`, hand directly to local `PushGatewayService`;
         else verify `ctx.devices.isActive(gateway)` and send `SystemPayload.PushWake(target, urgency)` via
         `SystemSender.sendPushWake(gateway, ...)`.
       - `PushTarget.UnifiedPush(endpoint, p256dh, auth, gateway)`:
         - If `gateway != null`: route `SystemPayload.PushWake` to `gateway` over Tor (same as FCM).
         - If `gateway == null`: suppress if `(target, endpoint)` is locally marked stale; else POST directly via
           `WebPushClient` (no VAPID) and mark stale on `TokenUnregistered`.
4. **Gateway side (`routing/push/PushGatewayService.kt` + `DefaultPushGatewayService.kt`):**
   - Declare `PushGatewayCredentialsProvider` port in `routing/push/` (implemented in wiring/orchestrator reading
     `KeySlot.PushGatewayFcmServiceAccount` and `KeySlot.PushGatewayVapidPrivate` on demand / cached in memory).
   - Wire `SystemPayload.PushWake` into `SystemInboundHandler` → `PushGatewayService.onPushWake(source, wake)`.
   - Validation & forwarding:
     - Return silently if local node has no active gateway credentials configured.
     - Verify `ctx.devices.isActive(source)` and `ctx.devices.isActive(wake.targetDeviceId)`.
     - Look up `target = ctx.devices.getPushTarget(wake.targetDeviceId)`.
     - Verify `target` names `ctx.localDeviceId` as its `gatewayDeviceId` (reject/ignore anything else — never acts as an
       open relay!).
     - Enforce per-`(targetDeviceId, urgency)` gateway coalescing window + bounded concurrency (`Semaphore(pushGatewayMaxInFlight)`).
     - Check stale-token map keyed by `(targetDeviceId, tokenOrEndpoint)` — skip if previously `TokenUnregistered` (cleared
       automatically when the device publishes a different token/endpoint).
     - Dispatch via `FcmClient` or `WebPushClient` (with gateway's VAPID key); record `TokenUnregistered` in stale map,
       expose live `StateFlow<PushGatewayStats>` (sent count, last error kind, timestamp) for UI diagnostics.
5. **Wiring (`DefaultRouter.kt`, `NodeGraph.kt`):**
   - Construct and start/stop both components cleanly in dependency order (no `launch`/`collect` in wiring).

**Tests & verification:**
- Unit tests with hand-written `FakeFcmClient`, `FakeWebPushClient`, `RecordingSystemSender`:
  - Never pushes when peer has an open link; pushes when no link is open.
  - Coalesces burst messages into 1 wake; allows urgent `CALL` wake through message cooldown.
  - Never pushes when `wakeOnOffline == false` (receipts/pings/sync/global events).
  - Gateway drops wakes from banned/unknown sources, for banned targets, or for targets registered to a different gateway.
  - Gateway suppresses subsequent sends after `TokenUnregistered` until target token changes on chain.
  - Direct UnifiedPush sends without gateway; gateway-bound UnifiedPush routes over `PushWake`.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest`.

**Exit criteria:** Router push dispatch + gateway forwarding fully tested in isolation and wired in `NodeGraph`;
governance tests green.

---

### Phase P5 — Runtime API (`PushService`) & Headless gateway bootstrap

**Status: done 2026-12-19.** What landed, and where it differs from the plan below:

- **Runtime API** (`orchestrator/runtime/push/`, public): `PushService` and `DefaultPushService`, and the vocabulary
  in `PushTypes.kt`. `OrchestratorRuntime.push` is wired in `DefaultOrchestratorRuntime`, which starts and stops it.
  - `gateways` lists the push-gateway entries of `IdentityReader.getActiveDeviceServices()` (this device's own
    included), sorted by owner name, then account, then device. It is recomputed on every
    `GlobalEventProjector.stateChanges`.
  - **`PushGatewayView` has no `online`**: presence is account-level by design, so there is no device-level online
    state to show. P8's picker shows the owner instead. It has no `hasVapid` either: `vapidPublicKey` (unpadded
    base64url of the uncompressed point) is null when the gateway has no VAPID key. `fcm` is
    `FcmClientConfig`, the one public type for the four identifiers.
  - **`LocalPushTargetView.Fcm` has no `tokenPrefix`**: a token is a capability and is never printed (the secrets
    standard), and nothing needs part of it. `UnifiedPush` shows only the endpoint's host (and port, without any
    userinfo). A target this version can't read shows as `None`.
  - **`LocalPushGatewayStatus.Active`** has `lastFailure: PushGatewayFailure?` and `lastFailureAt: Instant?`
    in place of `lastError`. It comes from this device's committed entry plus the router's gateway stats.
  - `registerFcmTarget` and `registerUnifiedPushTarget` validate the target first (`IllegalArgumentException`, like
    the wire types). They refuse `OnboardingActive`, or `NotReady` while this device is provisional. The gateway
    is then checked: a device that isn't active is `TargetNotFound`, and one that offers no gateway of that kind
    (no FCM project, or no VAPID key for a UnifiedPush target that names a gateway) is `TargetNotEligible`. The
    `GlobalEventRefusal` KDoc says so. A target equal to the committed one publishes nothing; `clearPushTarget`
    with no target publishes nothing either.
  - The three gateway methods refuse `NotOnboarded` (`OnboardingActive` for `disableGateway`) while onboarding,
    then hand over to the setup below.
- **Gateway setup** (`orchestrator/push/`, internal): `PushGatewaySetup` and `DefaultPushGatewaySetup` do the
  keyring and chain work, so the headless node uses it without a runtime. It reaches the keyring through
  `crypto.store.KeyStore` and the key formats through the `PushGatewayKeys` port (`wiring/DefaultPushGatewayKeys`
  over `FcmServiceAccount` and `VapidKeyPair`). Each operation runs under one lock.
    - `configureFcm` takes a validated `FcmClientConfig` and refuses, before touching anything: `NotOnboarded`, then
    `InvalidServiceAccountJson`, then `ProjectIdMismatch`, then `KeyringUnavailable`. It keeps a stored VAPID key
    that still decodes and makes a new one otherwise. It writes the changed slots, has the router reload its
    credentials, and then publishes the entry if it differs.
  - **The same identifiers with a new key file of the same project** replace the key without a chain event.
    Configuring the same thing again writes and publishes nothing.
  - **A refused publish rolls back**: the slots go back to what they held, the router reloads, and the refusal is
    `PublishFailed(NotReady)`.
  - `enableVapidOnly` publishes `PushGateway(fcm = null, …)` and then deletes the FCM key.
  - `disable` publishes the list without the entry (only if there was one), then deletes both slots and reloads. A
    delete that fails is logged.
  - **Every publish keeps the device's other committed services** and changes only the push-gateway entry.
    `PUSH_GATEWAY` is the only kind known today, so the test stands an `Unknown(2, …)` entry in for a future one.
  - `reconcile` (at start, below) makes the committed entry match the keyring. The FCM project stays only if the
    stored key file is of that project. The VAPID key published is the stored key's. With neither left, the entry is
    withdrawn. It looks up with `lookupKey` and changes nothing while the keyring doesn't answer, so a locked keyring
    never withdraws a working gateway.
- **Router side.**
  - `Router.pushGateway: LocalPushGateway` (`routing/router`) gives the setup `stats` and `reloadCredentials()`.
    `reloadCredentials()` drops the credentials P4 cached, so the next wake reads the keyring again.
  - `PushGatewayStats` moved from `routing/push/PushRoutingTypes.kt` (deleted) to `routing/router/PushGatewayTypes.kt`.
    It records a `PushGatewayFailure` (`TOKEN_UNREGISTERED`, `AUTH_FAILED`, `QUOTA_EXCEEDED`, `REJECTED`,
    `TRANSIENT_FAILURE`) and when it happened. `PushGatewayFailure` is public and reused by the GUI, like
    `TransportProblemKind`.
  - `DefaultPushGatewayCredentialsProvider` stays in wiring for the router.
  - New log events: `PUSH_GATEWAY_CHANGED` and `PUSH_GATEWAY_SETUP_FAILED`.
- **Headless bootstrap.**
  - `PushGatewayBootstrap` (`orchestrator/push`) is built and started by `NodeGraph` in every node mode, after the
    recovery responder and before the runtime. It waits until the global chain confirms this device: at once on an
    established node, or when the fold commits the device's own `DeviceAdded` on a new one (subscribed before the
    provisional check, so the commit can't slip between them). It then applies an import, if one is there, and
    reconciles. Each step is `guarded`: a keyring or file error is logged as `PUSH_GATEWAY_SETUP_FAILED`, the next
    step still runs, and nothing reaches the node scope (on Android an uncaught exception there ends the process).
  - The import file is `push-gateway-import.toml` in the data directory, read by
    `wiring/DefaultPushGatewayImportSource` (tomlkt; format below). An applied import is deleted with the key file
    it names. **Deleting does not scrub the disk blocks**: kotlinx-io has no portable in-place overwrite, and on
    flash or a journaling file system an overwrite wouldn't reach the old blocks anyway. An invalid or refused import
    is logged as `PUSH_GATEWAY_SETUP_FAILED` and kept, so the operator can fix it and restart.
  - `PushGatewayImport.Fcm.toString()` names only the project, never the key file's contents.
  - **There is no headless launcher yet.** `NodeMode.HEADLESS_RELAY` (the plan's `RELAY`) is accepted by the JVM
    `OrchestratorFactory`, but nothing in the repo starts a node in it; the desktop app starts `FULL_CLIENT`. The
    bootstrap runs on the desktop app too, so the import file works there today.
- **Tests.**
  - `DefaultPushGatewaySetupTest` (25) covers each refusal (a mismatched `project_id` touches no slot) and the key
    written before the publish. It also covers: the same config twice publishing once; a new key file replacing the
    key without an event; rollback on a refused publish; keeping or replacing a stored VAPID key; keeping another
    service on configure and disable; VAPID-only dropping the FCM key; disable withdrawing the entry and deleting
    both slots; and each reconcile case.
  - `DefaultPushServiceTest` (21) covers: idempotent FCM and UnifiedPush registration (one event); a new token
    publishing; `TargetNotFound`/`TargetNotEligible`; onboarding and provisional refusals; clear as a no-op; the
    target view hiding the token and showing the host; `gateways` at start and after a fold change; and
    `localGatewayStatus` following the entry and the stats.
  - `PushGatewayBootstrapTest` (9) covers each import kind applied and deleted, invalid and refused imports kept,
    the wait for this device's own `DeviceAdded`, reconcile running, and an unreadable import logged with reconcile
    still running.
  - `DefaultPushGatewayImportSourceTest` (9, real files) and `DefaultPushGatewayKeysTest` (4) cover the wiring.
  - Two `DefaultPushGatewayServiceTest` cases were added for the reload and the failure kinds.
  - The shared doubles are `FakeGlobalEventProjector`, `FakePushGatewayKeys` and `PushSetupWorld`
    (`orchestrator/push/PushSetupTestFixtures.kt`), and `RecordingLocalPushGateway` (testfixtures).
- **Whitelists.** `PublicApiSurfaceTest` lists the `runtime.push` types and `routing.router.PushGatewayFailure`.
  `GuiApiBoundaryTest` allows `PushGatewayFailure`, `FcmClientConfig`, `PushWakeUrgency`, `PushWakeMarker` and
  `Base64Url`.

#### Headless gateway setup (Raspberry Pi or any always-on node)

Run by the operator of the node that becomes the network's gateway. The Firebase steps are needed only for FCM. A
VAPID-only gateway (UnifiedPush through ntfy, Sunup and the like, no Google account) skips them.

1. **Firebase project** (once per network): in the Firebase console create a project and add an Android app with
   package `org.yapyap` (add `org.yapyap.debug` too if debug builds should get pushes). No `google-services.json`
   is shipped: the app is initialized at run time from the four identifiers (P0).
2. **The four public identifiers**, from the app's settings or its `google-services.json`: project ID
   (`project_info.project_id`), application ID (`client[].client_info.mobilesdk_app_id`), API key
   (`client[].api_key[].current_key`) and sender ID (`project_info.project_number`). These are public: they go on
   the global chain.
3. **Service-account key:** Project settings → Service accounts → Generate new private key. The JSON file is the
   gateway's secret. It never leaves this node's keyring once imported, so copy it over a channel you trust (`scp`),
   not through chat or e-mail.
4. **Import file:** with the node stopped, write `push-gateway-import.toml` into the node's data directory, next to
   the key file:

   ```toml
   gateway = "fcm"                  # or "vapid-only" (needs no other key), or "off"
   projectId = "my-network-push"
   applicationId = "1:1234567890:android:0123456789abcdef"
   apiKey = "AIza..."
   gcmSenderId = "1234567890"
   serviceAccountFile = "my-network-push-firebase-adminsdk.json"   # absolute, or relative to the data directory
   ```

5. **Start the node.** Once the device is confirmed on the global chain, the log shows `PUSH_GATEWAY_CHANGED`
   ("import applied and deleted"), and both files are gone. On a refusal it shows `PUSH_GATEWAY_SETUP_FAILED` with
   the reason (`ProjectIdMismatch`, `InvalidServiceAccountJson`, `KeyringUnavailable`, …) and keeps the files: fix
   them and restart. The deleted file's blocks are not scrubbed, so on a shared or untrusted disk use an encrypted
   or tmpfs data directory.
6. **Replacing the key** (rotation): write the same identifiers with the new key file and restart. The key is
   replaced in the keyring without a chain event. Revoke the old key in the Firebase console afterwards.
7. **Turning it off:** a file with only `gateway = "off"` withdraws the entry and deletes both keyring slots at the
   next start. Phones that named this gateway fall back as P6 describes.

Caveats:
- On Linux the keyring is the Secret Service (java-keyring over D-Bus). A headless Pi has one only with a keyring
  daemon running and unlocked in the node's session; the setup has not been tried on a Pi yet.
- While the keyring doesn't answer, an `fcm` or `vapid-only` import is refused as `KeyringUnavailable` and kept, and
  reconcile leaves the committed entry as it is. `off` still withdraws the entry. A slot it can't delete is logged
  (`PUSH_GATEWAY_SETUP_FAILED`) and stays in the keyring, unused, until the next `off`.
- Until a headless launcher exists, the node is the desktop app (`FULL_CLIENT`). The import file goes in its data
  directory, or, since P8, the desktop's Settings → Push gateway does the same.

**Goal.** Expose push gateway management and mobile push target registration through `OrchestratorRuntime.push`, plus
enable headless (`NodeMode.RELAY`) nodes to configure and advertise a push gateway without a GUI.

**Depends on:** P4.

**Read first:**
- `.maister/docs/standards/frontend/gui-boundary.md`
- `.maister/docs/standards/architecture/api-surface.md`
- `.maister/docs/standards/architecture/composition-root.md`
- `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/OrchestratorRuntime.kt`
- `core/src/jvmTest/kotlin/org/yapyap/PublicApiSurfaceTest.kt`
- `composeApp/src/jvmTest/kotlin/org/yapyap/GuiApiBoundaryTest.kt`
- `core/src/jvmMain/kotlin/org/yapyap/wiring/OrchestratorFactory.jvm.kt`

**Work:**
1. **Public runtime API (`core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/push/`):**
   - `PushTypes.kt`:
       -
       `PushGatewayView(deviceId: PeerId, ownerAccountId: AccountId, ownerDisplayName: String, fcm: FcmClientConfig?, hasVapid: Boolean, vapidPublicKeyBase64Url: String?, online: Boolean)`
     - `LocalPushTargetView` (sealed: `None`, `Fcm(gatewayDeviceId, tokenPrefix)`, `UnifiedPush(endpointHost, gatewayDeviceId)`)
     - `LocalPushGatewayStatus` (sealed: `Disabled`, `Active(fcmProjectId: String?, hasVapid: Boolean, wakesForwarded: Long, lastError: PushGatewayErrorKind?)`)
       - `PushGatewayConfigRefusal` (sealed: `NotOnboarded`, `InvalidServiceAccountJson`, `ProjectIdMismatch`,
         `KeyringUnavailable`, `PublishFailed(GlobalEventRefusal)`)
   - `PushService.kt` + `DefaultPushService.kt`:
     - `val gateways: StateFlow<List<PushGatewayView>>` (the push-gateway entries of `IdentityReader.getActiveDeviceServices()`, recomputed with `Presence` on `GlobalEventProjector.stateChanges`)
     - `val localTarget: StateFlow<LocalPushTargetView>`
     - `val localGatewayStatus: StateFlow<LocalPushGatewayStatus>`
     - `suspend fun registerFcmTarget(gatewayDeviceId: PeerId, token: String): Outcome<GlobalEventRefusal>` (idempotent no-op if committed target already matches!)
     - `suspend fun registerUnifiedPushTarget(endpointUrl: String, p256dhPublicKey: ByteArray, authSecret: ByteArray, gatewayDeviceId: PeerId?): Outcome<GlobalEventRefusal>` (idempotent!)
     - `suspend fun clearPushTarget(): Outcome<GlobalEventRefusal>`
     -
     `suspend fun configureFcmGateway(config: FcmClientConfig, serviceAccountJson: String): Outcome<PushGatewayConfigRefusal>` —
     validates the key JSON & `project_id` match, writes `KeySlot.PushGatewayFcmServiceAccount`, ensures
     `KeySlot.PushGatewayVapidPrivate` exists, publishes the device's services with its `PushGateway` entry set,
     refreshes gateway credentials.
     - `suspend fun enableVapidOnlyGateway(): Outcome<PushGatewayConfigRefusal>` — generates/loads `KeySlot.PushGatewayVapidPrivate`, publishes the device's services with `PushGateway(fcm = null, vapidPublicKey = ...)`.
     - `suspend fun disableGateway(): Outcome<GlobalEventRefusal>` — publishes the device's services without its `PushGateway` entry (an empty list when it offered nothing else), removes both gateway keyring slots.
     - Each of the three publishes the device's whole list, because the latest `SetDeviceServices` replaces it. The
       list is built from the device's own committed services with only the push-gateway entry changed, so a gateway
       change never drops another service the device offers.
   - Add `public val push: PushService` to `OrchestratorRuntime` and wire `DefaultPushService` in `DefaultOrchestratorRuntime`.
   - Update `PublicApiSurfaceTest` whitelist (and `GuiApiBoundaryTest` only if any shared vocabulary outside `orchestrator.runtime.*` is needed).
2. **Headless relay support (`NodeMode.RELAY`):**
   - `NodeMode.RELAY` has `runtime == null`. Add a small `PushGatewayBootstrap` component in `NodeGraph` (runs in all
     modes) that checks on boot: if a one-time import config (e.g., `push-gateway-import.toml` / CLI flag passed to
     headless launcher) is present, imports the service-account JSON into the keyring, securely deletes the plaintext
     import file, and ensures the device's committed push-gateway entry matches local keyring credentials on startup. Document the
     exact headless Raspberry Pi setup flow.

**Tests & verification:**
- `DefaultPushServiceTest`: idempotent re-registration does not append duplicate global events; mismatched `project_id`
  refused cleanly without touching keyring; disable clears keyring + publishes the list without the gateway entry; a
  gateway publish keeps the device's other committed services; `gateways` flow updates on fold changes.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`.

**Exit criteria:** Full runtime API + headless bootstrap green; `PublicApiSurfaceTest` and `GuiApiBoundaryTest` green.

---

### Phase P6 — Android `play`/`foss` flavors, cold-start FCM init & UnifiedPush receiver

**Status: done 2026-12-20**, except wake delivery on a device, which is the owner's (last item). What landed, and
where it differs from the plan below:

- **Flavors** (`androidApp/build.gradle.kts`). Dimension `distribution`, flavors `play` and `foss`, same package
  (the debug build stays `org.yapyap.debug`). `dependenciesInfo` is still off.
  - **play only:** `firebase-messaging` 26.0.3, with `play-services-tasks` 18.4.1 and `play-services-basement` 18.9.0
    declared beside it. Firebase's POM declares those two runtime-only, and `PlayFcmBridge` compiles against `Task`
    and `GoogleApiAvailabilityLight`. There is no Google Services plugin.
  - **Both flavors:** `org.unifiedpush.android:connector` 3.3.6 goes in `composeApp`'s androidMain, not in
    `androidApp`: the service and the manager that use it are flavor-free and live there.
  - **`:androidApp:checkFossDependencies`** walks the resolved graph of `fossReleaseRuntimeClasspath`. It fails on a
    `com.google.firebase`, `com.google.android.gms` or `com.google.android.datatransport` module. It is wired into
    `check` and run by both workflows. Pointed at the play classpath it fails, listing them. It walks the graph, not
    the artifacts: `composeApp`'s AGP artifact variants are ambiguous without an artifact type.
  - **Workflows.** `android-release.yml` runs the check, builds both flavors and names each APK
    `YapYap-<version>-<flavor>-<abi>.apk` (AGP's output is now `apk/<flavor>/release/androidApp-<flavor>-<abi>-release.apk`),
    with checksums beside them. `android.yml` builds both debug APKs and runs the check.
- **The flavor bridge is two narrow interfaces, not one** (`composeApp/src/androidMain`):
  - `FcmBridge` (`isAvailable`, `initialize`, `token`, `deleteToken`) is the only per-flavor part. `YapYapApplication`
    is now abstract with `createFcmBridge(): FcmBridge?`. Each flavor's `FlavorApplication` (the manifest's
    `android:name`) returns `PlayFcmBridge` or null. **`initialize` takes the four identifiers as strings**:
    `:androidApp` sees no core type (it depends on `:composeApp` only, and `:composeApp` uses the core as
    `implementation`).
  - `UnifiedPushBridge` (`distributors`, `defaultDistributor`, `register(distributor, vapidPublicKey)`, `unregister`)
    is `ConnectorUnifiedPushBridge` in both flavors. It uses `saveDistributor` and then `register`, and the
    connector's `resolveDefaultDistributor` only when it is `Found`.
  - Saving the four identifiers, the token and the distributor list are done by the manager, not the bridge (below).
- **`play`** (`androidApp/src/play`): the manifest removes `FirebaseInitProvider` and declares
  `YapFirebaseMessagingService`. In the release manifest it comes before Firebase's own service, which has priority
  -500. `onMessageReceived` logs the delivered and original priority and hands the urgency to the hook.
  `onNewToken` tells the manager to read the token again; the token is never logged.
  - **Not stored while the node is stopped:** the next Running pass asks Firebase for the token, so a refresh that
    came while stopped is published then.
  - **Registration tokens are deprecated.** firebase-messaging 25.1.0 (June 2026) deprecated `getToken`,
    `deleteToken` and `onNewToken` for Firebase installation IDs. The new flow is `register()`, `onRegistered(fid)`
    and `unregister()`, and it needs `<meta-data android:name="firebase_messaging_installation_id_enabled"
    android:value="true"/>`. The flag makes the token calls throw. The HTTP v1 send then goes to `message.fid`, and
    `message.fid` refuses tokens. P3's `FcmClient` sends `message.token`, which Google calls deprecated and "will be
    removed in the future", with no date. So the shell keeps the token flow that P0 tested, with
    `@Suppress("DEPRECATION")` and the reason in `PlayFcmBridge`'s KDoc.
  - **Moving to IDs is one change across the gateway's sender and this bridge**, and it needs a check on a phone
    that a runtime-initialized default app registers an ID. That is an open item for P9 or after (see the end of
    this list).
- **UnifiedPush:** `YapUnifiedPushService` (a connector `PushService`, declared in the main manifest).
  - `onNewEndpoint` decodes the keys and hands the endpoint to the manager; keys that don't decode count as
    `INTERNAL_ERROR`.
  - `onMessage` takes only a message the connector decrypted. A plain POST to the endpoint is logged and dropped,
    since anyone who has seen the endpoint can send one.
  - `onRegistrationFailed` hands the connector's `FailedReason` straight to the manager.
  - **`onUnregistered` does not clear the target itself.** The manager drops the registration and reconciles, which
    clears the target when no other distributor is left. A distributor still installed is remembered as declined
    (`declinedDistributor`), because the user unregistered on its screens. One that was uninstalled can be chosen
    again.
- **`AndroidPushManager`** (`composeApp/src/androidMain`), built and started by `YapYapApplication`.
  - It reconciles while a node is `Running`, on each change of `push.gateways`, of the prefs, or of what FCM or the
    distributor reported, one pass at a time on the latest. Its `status` is a closed `AndroidPushStatus` for P8,
    including `RestartRequired`, `WaitingForDistributor`, `DistributorRefused` and `PublishRefused`. Nothing shows it
    yet.
  - **FCM gateway order:** the preferred one, then the one the committed target names, then one of the Firebase
    project this process already runs, then the first. A withdrawn gateway falls to the next.
  - **A project other than the process's** is saved and reported as `RestartRequired(gateway)`, and the target stays
    as it was. The manager doesn't end the process itself: restarting it is P7's process management, and telling the
    user is P8.
  - **UnifiedPush distributor order:** the picked one, then the registered one, then the system default. None
    installed, or several with none picked, is `Unavailable(NO_DISTRIBUTOR)`. Its wakes go through the preferred
    gateway when that one has a VAPID key.
  - **`VAPID_REQUIRED`** retries once through the first gateway with a key, or waits for one.
  - **A registration is sent again** only when what is asked changes, or once per run while unanswered. Some
    distributors may give a new endpoint, and so a new chain event, for each registration.
  - **Auto** takes FCM when the bridge is there, Play services are available and a gateway offers FCM. Otherwise it
    takes UnifiedPush. A switch to FCM unregisters the distributor only once a token was issued.
  - **What is not used is withdrawn:** the token deleted, the distributor unregistered, the target cleared.
  - **foss never reaches Firebase.** Its bridge is null, so a saved FCM project is dropped and an FCM choice is
    `Unavailable(NO_PLAY_SERVICES)`.
  - **Cold start:** `initOnColdStart()` in `onCreate` initializes `[DEFAULT]` from the saved project, before an FCM
    delivery can arrive.
  - **Storage:** the saved project and the UnifiedPush registration are one file,
    `noBackupFilesDir/push-registration.json`, written to a temporary file and moved into place. It is not the plan's
    `push-fcm-config.json`. A missing or unreadable file reads as no registration. It holds no token, and the
    endpoint's keys and URL never reach `toString` or the log.
- **Prefs come in P6, not P7:** the manager reads them. `UiPreferences.push` is `PushPrefs(provider =
  PushProviderChoice.AUTO, preferredGatewayId, unifiedPushDistributor)`. Old files decode with the defaults
  (`ignoreUnknownKeys` and defaults, as `init_oldFileWithStringThemeAndRemovedFields_decodes` covers). No screen sets
  them yet (P8).
- **The hook** is `BackgroundRunner.onPushWake(source, urgency)`, not `app.onPushWake`. It only logs
  (`YapYapPush`: "Push wake through FCM for a CALL"); P7 starts the node from it. The urgency comes from the wake
  marker parsed once in core (`PushWakeMarker.urgencyOf`, FCM data or WebPush JSON body); an unknown or missing code
  is explicitly treated as a message wake by the shell. `NodeService`'s
  special-use description still says no push server wakes it; P7 changes that along with the service.
- **R8 and the APKs.** `assemblePlayRelease` and `assembleFossRelease` build; on this phone host that took 46 minutes.
  - **The foss dex has no `com.google.firebase`, `com.google.android.gms` or `com.google.android.datatransport`
    class**, and its manifest has no Google component or permission. The play dex keeps by name every registrar and
    backend Firebase finds through meta-data, plus `YapFirebaseMessagingService`, `YapUnifiedPushService` and
    `FlavorApplication`. Neither manifest has `FirebaseInitProvider`.
  - **No new keep rule:** Firebase's consumer rules, AAPT's manifest rules and the default Parcelable rule cover the
    rest, and the connector calls Tink's WebPush primitives directly, without keysets or protobuf.
    `proguard-rules.pro`'s header says so.
- **Tests** (`composeApp/src/androidHostTest`, hand-written doubles in `AndroidPushTestFixtures.kt`).
  - `AndroidPushManagerTest` (23) covers:
    - FCM: publish and save the project; a new token published while the same one publishes nothing; the gateway
      order and the fallbacks when one is withdrawn; another project asking for a restart; cold start; the token
      failure that keeps UnifiedPush.
    - UnifiedPush: no Play services; foss refusing FCM; `VAPID_REQUIRED` once and waiting for a gateway; a VAPID
      gateway withdrawn; the two unregister cases; several distributors; the once-per-run resend; and the endpoint
      published.
    - Choices: Off and UnifiedPush withdrawing FCM, and a refused publish.
  - `PushWakeUrgencyTest` (4) and `PushRegistrationFileTest` (3, real files) cover the marker and the file.
- **Not done here; the owner's** (ground rule: real-phone runs and Firebase credentials):
  - **Wake delivery on a device.** Both services are in both release manifests and their parsing is tested, but no
    FCM or UnifiedPush wake was delivered on a phone in P6. Neither was a release APK's cold-start registration.
    No emulator runs on this host, and the phone here is the owner's.
  - **A UnifiedPush check on the debug build:**
    1. Install `ntfy` and `installPlayDebug` or `installFossDebug`. Auto picks ntfy as the only distributor.
    2. Wait for the endpoint's host under Settings → Notifications (shown since P8), or for the `SetPushTarget`
       event.
    3. Close the link (the push mode, which since P7 is the only one that registers; node stopped).
    4. Send a message to that account from the desktop.
    5. `adb logcat -s YapYapPush` should show "Push wake through UnifiedPush for a MESSAGE" (since P7 followed by
       how it was held, and the node boots; P7's Status has the whole walkthrough).
  - **The FCM check** needs a gateway with the owner's Firebase project (P5's import file), then the same steps on
    the play build.
  - **Open item: installation IDs** instead of registration tokens (above). This is a protocol-side change
    (`FcmClient` to `message.fid`) plus the bridge and the manifest flag. Decide before P9's real-phone run;
    recommended there, once a runtime-initialized app is seen registering an ID.
- **Standards** (owner decision, 2026-12-20): `global/release-build.md` gains "The foss flavor carries no Google
  services" (the `checkFossDependencies` gate), and `frontend/gui-boundary.md` gains "An interface `:androidApp`
  implements takes plain values".

**Goal.** Wire Android push reception for both flavors: `play` (runtime-initialized FCM + UnifiedPush) and `foss`
(UnifiedPush only, zero Play Services), without violating `GuiApiBoundaryTest` or R8 release builds.

**Depends on:** P0, P5.

**Read first:**
- `.maister/docs/standards/frontend/gui-boundary.md`
- `.maister/docs/standards/global/release-build.md`
- `androidApp/build.gradle.kts`
- `androidApp/src/main/AndroidManifest.xml`
- `androidApp/proguard-rules.pro`
- `.github/workflows/android-release.yml`
- `composeApp/src/androidMain/kotlin/org/yapyap/YapYapApplication.kt`

**Work:**
1. **Product flavors (`androidApp/build.gradle.kts`):**
   - Add `flavorDimensions += "distribution"` with `create("play")` and `create("foss")`.
   - Add `firebase-messaging` (pinned in `gradle/libs.versions.toml`, no Google Services Gradle plugin!) to
     `playImplementation` ONLY.
   - Add `org.unifiedpush.android:connector:3.3.6` (pinned in `gradle/libs.versions.toml`) to `implementation` (shared
     by both `play` and `foss` — 100% FOSS!).
   - Keep `dependenciesInfo { includeInApk = false; includeInBundle = false }`.
   - Update `.github/workflows/android-release.yml` (and `.github/workflows/android.yml`) to build and verify both
     `play` and `foss` release APKs (`YapYap-<ver>-play-<abi>.apk` and `YapYap-<ver>-foss-<abi>.apk` + checksums).
2. **Flavor bridge interface (`composeApp/src/androidMain/kotlin/org/yapyap/PushTransportBridge.kt`):**
   - Since `:composeApp` is a KMP library with no flavors, define a narrow interface `AndroidPushBridge` implemented by
     `androidApp/src/play/` (`PlayPushBridge`) and `androidApp/src/foss/` (`FossPushBridge`), supplied by `MainActivity`/
     manifest or `Application` subclass in `:androidApp` (`PlayYapYapApplication` / `FossYapYapApplication`, or
     service-free flavor provider class in the same package `org.yapyap.createAndroidPushBridge(context)` compiled per
     flavor!).
   - Interface capabilities:
     - `val supportsFcm: Boolean`
     - `fun initCachedFcmOnColdStart(context: Context)` (called synchronously in `YapYapApplication.onCreate()`)
     - `suspend fun registerFcm(config: FcmClientConfig): Result<String>` (caches 4 public fields in
       `push-fcm-config.json`, initializes `[DEFAULT]` `FirebaseApp` if this process has none, fetches token; a
       different project than the one initialized needs a process restart, since re-initializing a project already
       used in the process fails on Firebase's heartbeat DataStore — P0)
     - `suspend fun unregisterFcm()` (deletes token & cached config)
     - UnifiedPush distributor listing (`availableDistributors(): List<PushDistributorInfo>`), `registerUnifiedPush(distributor, vapidPublicKey)`, `unregisterUnifiedPush()`.
3. **`play` flavor (`androidApp/src/play/`):**
   - `AndroidManifest.xml`: remove `com.google.firebase.provider.FirebaseInitProvider` (`tools:node="remove"`); declare
     `YapFirebaseMessagingService` with `com.google.firebase.MESSAGING_EVENT` intent filter (`android:exported="false"`).
   - `YapFirebaseMessagingService`:
     - `onMessageReceived(message)`: parse urgency (`"m"` / `"c"`), log `priority` vs `originalPriority` (to spot FCM
       deprioritization), call `app.onPushWake(PushWakeSource.FCM, urgency)`.
     - `onNewToken(token)`: forward new token to `AndroidPushManager` to republish `registerFcmTarget(...)` when node is
       running (or persist pending token to publish on next boot).
4. **UnifiedPush (`composeApp/src/androidMain/` or `androidApp/src/main/`):**
   - `YapUnifiedPushService : PushService()` declared in main manifest (`exported="false"`, action
     `org.unifiedpush.android.connector.PUSH_EVENT`; connector 3.3.6 deprecates `MessagingReceiver`, and its own
     exported receiver forwards to this service — P0):
     - `onNewEndpoint(endpoint, instance)`: extract `endpoint.url`, `pubKeySet.pubKey`, `pubKeySet.auth` and
       store/publish `registerUnifiedPushTarget(...)`.
     - `onRegistrationFailed(reason, instance)`: if `reason == FailedReason.VAPID_REQUIRED` (not seen from ntfy or
       Sunup in P0; kept for other distributors), check for an advertised network gateway whose `vapidPublicKey` is
       set (P5 dropped `hasVapid`) and retry registration once with that gateway's `vapidPublicKey`; otherwise surface error state to settings UI.
     - `onUnregistered(instance)`: clear local UnifiedPush registration and call `clearPushTarget()`.
     - `onMessage(message, instance)`: the connector has already decrypted RFC 8291 (`message.decrypted`); parse the
       wake marker and call `app.onPushWake(PushWakeSource.UNIFIED_PUSH, urgency)`.
5. **`AndroidPushManager` (controller in `composeApp/src/androidMain/`):**
   - Collects `OrchestratorRuntime.push.gateways` + saved Android push prefs (`PushProviderChoice`: `AUTO`, `FCM`,
     `UNIFIED_PUSH`, `OFF`, preferred `gatewayDeviceId`, preferred UnifiedPush distributor).
   - Automatically reconciles registration when the node reaches `Running`, when the chosen gateway drops its
     push-gateway entry (switches to next available gateway or surfaces warning), or when a pending `onNewToken` arrived
     while stopped.
6. **R8 release build check (`androidApp/proguard-rules.pro`):**
   - Build both `:androidApp:assemblePlayRelease` and `:androidApp:assembleFossRelease`.
   - Test cold-start FCM + UnifiedPush registration on release APKs; add commented keep rules ONLY for anything
     actually loaded by name and uncovered by library consumer rules.

**Tests & verification:**
- Unit tests for `AndroidPushManager` reconciliation logic (gateway switch, withdrawal, `VAPID_REQUIRED` retry,
  idempotent token publish, `foss` build never calls FCM).
- Build and verify both `:androidApp:assemblePlayDebug`, `:androidApp:assembleFossDebug`,
  `:androidApp:assemblePlayRelease`, `:androidApp:assembleFossRelease`.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`.

**Exit criteria:** Both `play` and `foss` release APKs build cleanly with zero Play Services classes in `foss`
(verified via `apkanalyzer` / dex inspect), and both FCM and UnifiedPush receivers deliver wakes to a stubbed hook.

---

### Phase P7 — Android process management (`BackgroundMode.PUSH` & wake hold)

**Status: done 2026-12-20**, except the device walkthrough, which is the owner's (last item). What landed, and where
it differs from the plan below:

- **`BackgroundMode.PUSH`** (`"push"`) is the default of `NotificationPrefs.background`, so a new install (no
  `ui-prefs.json`) takes it.
  - **A saved file keeps its mode** (Settled Decision 8). The preferences encode their defaults, so every file
    written since the mode came (mobile Phase 4) holds one. An install that never changed it stays always on;
    moving those installs to push too would be the owner's call (`plan.md`, still open).
  - **"Periodic until configured" needs no switch.** The push mode is the periodic mode plus wakes, so until a
    gateway or a distributor is there to register with, it simply syncs periodically, and it registers as soon as
    one is.
  - The Notifications pane offers Push, Periodic and Always on, with a description of each. The push method,
    gateway and distributor controls are P8's.
  - `PushPrefs` came in P6, since the manager reads it.
- **Only the push mode registers for push.** `UiPreferences.activePush()` is the user's `push` in the push mode
  and the same with `provider = OFF` in the others, and `AndroidPushManager` reads that. Leaving the push mode
  withdraws the target the next time the node runs. A wake from a registration not yet withdrawn opens a window in
  the periodic mode as in the push mode; in the always-on mode it only starts `NodeService`.
- **`BackgroundRunner` is host-tested now**, through two ports: `BackgroundNode` (`SessionBackgroundNode` over
  `YapSession`) and `BackgroundPlatform` (`AndroidBackgroundPlatform`: `NodeService`, WorkManager, the process).
  The periodic logic is the same, and the push mode runs it: no resident service, the activity's resume boots the
  node, it lingers 1 minute after the app leaves the screen, and a call runs `NodeService` until it ends.
  - **The fallback sync keeps the periodic mode's cadence**, a 15-minute request. The plan's "slow fallback (e.g.
    30–60 min)" was not adopted, since nothing measured says what a longer one saves or costs. P9's battery
    numbers decide it (owner).
- **The wake window** (`BackgroundRunner.onPushWake()`):
  - **Ignored** while the app is on screen with its node running.
  - **It lasts `SYNC_WINDOW` (3 minutes), the periodic run's window**, not a window of seconds. P0's 4.9–6.4 s to
    the waiting message and 16 s self-dial were emulator numbers with Tor's state cached; P9 decides whether real
    phones let it be shorter. A wake while a window is open moves its end to a full window from that wake: one boot
    and one service start for a burst.
  - **Both sources try `NodeService` first:** the high-priority FCM exemption, or a distributor's raise to the
    foreground. When Android refuses it (`NodeService.start` now returns false), an expedited `PushWakeWorker`
    holds the window: unique work `wake`, `APPEND_OR_REPLACE`, `NetworkType.CONNECTED`, and
    `RUN_AS_NON_EXPEDITED_WORK_REQUEST` out of quota. This differs from the plan, where FCM had no fallback: an FCM
    message that FCM delivers at normal priority brings no exemption.
  - **The worker is idempotent:** a run holds at least a full window from its own start, so a run that waited for a
    network, was stopped, or comes again after the process died still syncs.
  - **The window's end is decided under a lock together with the wakes**, so a wake either moves the end or opens
    the next window; it is never lost between the two.
  - **A ringing call holds the node:** every hold (sync, linger, wake) waits for a call ringing here to stop
    (`AndroidCallSink.ringing`, bounded by the core's 45 s `callRingWindow`). The periodic mode gains this too. An
    active call keeps the node and the service as before, and the node lingers when it ends off screen.
  - **Not done: extending the window while messages arrive.** The dispatcher sends no wake to a device with an open
    link, so messages over the window's link don't extend it. A conversation that goes on past the window costs
    another wake and boot. P9 shows whether that matters.
  - **The urgency changes nothing.** A call's wake is held by its ringing. P6's `PushWakeSource` went, since
    nothing branched on it. Each service logs the wake and its `PushWakeHandling` (`IGNORED`, `EXTENDED`,
    `SERVICE`, `WORKER`, `ALWAYS_ON`): `Push wake through FCM for a MESSAGE: SERVICE; delivered at high priority,
    sent at high` (tag `YapYapPush`).
- **`NodeService`**:
  - A start runs only while `BackgroundRunner.serviceWanted()` says so: always on, a call, or a wake window.
  - It returns `START_STICKY` only in the always-on mode, and `START_NOT_STICKY` otherwise.
  - A wake window's notification reads "Getting new messages" and "Woken by a push, for a few minutes".
  - The special-use subtype in the manifest now describes push wakes.
- **`BootReceiver`** starts the service in the always-on mode only, as before; the push mode joins the periodic one.
- **A restart for another Firebase project** (left to P7 by P6). `AndroidPushManager.restartPending` is true while
  the saved project is another than the one this process initialized. Unlike `RestartRequired`, it outlives the
  node.
  - When a hold ends with the node stopped, nothing wanting the service and a restart pending, the runner ends the
    process. `AndroidBackgroundPlatform.endProcess` doesn't while an activity is visible (importance foreground or
    visible). It flushes the preferences first.
  - The next start initializes the saved project and publishes the new target. That start may be WorkManager
    running the interrupted job again, a periodic run, a wake through the old target (still published until then),
    or the user.
- **The battery exemption** is still asked only in the always-on mode (`MainActivity`). P8 may offer it in the
  UnifiedPush settings.
- **No new keep rule.** WorkManager's consumer rules keep a worker it reaches by name (`-keepnames` on every
  `ListenableWorker`, its constructors kept), and `PushWakeWorker` is referenced from its request.
- **Tests** (`composeApp/src/androidHostTest`, virtual time through `testScheduler.timeSource`, hand-written doubles
  in `BackgroundTestFixtures.kt`: `FakeOrchestrator`, `FakeBackgroundNode`, `RecordingBackgroundPlatform`):
  - `BackgroundRunnerTest` (15) covers:
    - The window: it opens and ends, boots the node and starts the service, and stops both. A coalesced wake moves
      the end with one boot. A wake after the end opens a new window. A wake on screen is ignored.
    - Holds: a call at the window's end keeps the node and the service, then lingers; a ringing call holds until it
      stops.
    - Fallback: a refused service gets the worker, and a second wake only extends.
    - The worker rerun in a new process holds a whole window.
    - Always on: a wake only starts the service.
    - Restart: the process ends at the window's end when a restart is pending, not otherwise, and not with the app
      back on screen.
    - Periodic linger, and the switch to always on.
  - `AndroidPushManagerTest` +2 (`restartPending`).
  - `UiPreferencesControllerTest` +2 (a new install takes push; a saved mode is kept) and `UiPreferencesTest` (2,
    `activePush`).
- **The gate** (`check :core:testAndroidHostTest :composeApp:testAndroidHostTest`, with both debug APKs and
  `lintPlayDebug`):
  - `composeApp` Android host tests pass, 635 of 635. The core is unchanged: 2384 Android host and 2966 JVM tests,
    all passing. `GuiApiBoundaryTest` passes.
  - `checkFossDependencies`, `checkComposeStringValues` and lint of both flavors pass. Lint shows the same warnings
    as before the flavors, none in a file P7 changed beyond a comment.
  - Only the two known host-only failures remain, as in P6: `:core:verifyCommonMainYapYapDatabaseMigration` (the
    SQLite native) and 85 `composeApp` jvmTest failures in the same 14 GUI classes, all `HeadlessException`.
  - `assemblePlayRelease` and `assembleFossRelease` build (40 minutes on this phone host). R8 keeps
    `org.yapyap.PushWakeWorker` by name with its `(Context, WorkerParameters)` constructor in both, as it keeps
    `SyncWorker`. The foss dex still has no `com.google.firebase`, `com.google.android.gms` or
    `com.google.android.datatransport` class.
- **Not done here; the owner's** (no emulator runs on this host, and the phone is the owner's):
  - **The walkthrough on a device**, debug build, push mode, a desktop peer in the same network:
    1. `am kill org.yapyap.debug` with the app off screen. That ends the process without the stopped state, unlike
       a force stop, which drops wakes (P0).
    2. Send a message from the desktop.
    3. `adb logcat -s YapYapPush` shows the wake and `SERVICE`, or `WORKER` (UnifiedPush on API 31 in P0).
    4. The message notifies.
    5. About 3 minutes later `adb shell dumpsys activity services org.yapyap.debug` lists no `NodeService`.
    6. Run it with FCM on the play build (a gateway with the owner's Firebase project) and with ntfy on the foss
       build.
    7. Optionally ring a call from the desktop: it rings, and the node stays up until it stops ringing.
  - **Owner choices:** the fallback cadence in the push mode (kept at 15 minutes), the wake window (kept at 3
    minutes), and whether existing always-on installs move to push.

**Goal.** Replace continuous background execution with push-driven wake holds, keeping periodic sync as fallback and
`ALWAYS_ON` as opt-in.

**Depends on:** P6.

**Read first:**
- `.maister/docs/standards/frontend/state.md`
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/prefs/UiPreferences.kt`
- `composeApp/src/androidMain/kotlin/org/yapyap/BackgroundRunner.kt`
- `composeApp/src/androidMain/kotlin/org/yapyap/NodeService.kt`
- `composeApp/src/androidMain/kotlin/org/yapyap/SyncWorker.kt`
- `composeApp/src/androidMain/kotlin/org/yapyap/BootReceiver.kt`
- `composeApp/src/androidMain/kotlin/org/yapyap/YapYapApplication.kt`

**Work:**
1. **`BackgroundMode` (`UiPreferences.kt`):**
   - Add `BackgroundMode.PUSH` (`@SerialName("push")`).
   - Add local Android push prefs slice (`PushPrefs`: `provider: PushProviderChoice`, `preferredGatewayId: String?`,
     `unifiedPushDistributor: String?`).
   - Migration: preserve any user's previously stored `BackgroundMode`; for fresh installs (no stored prefs file), default
     to `PUSH` when a push transport is usable (or `PERIODIC` until configured — document exact UX transition cleanly).
2. **`BackgroundRunner` push wake lifecycle:**
   - Implement `BackgroundMode.PUSH` branch:
     - Stops any resident `NodeService` (no continuous foreground service).
     - Keeps slow fallback periodic `SyncWorker` scheduled (e.g., 30–60 min, network constraint) so a missed wake or
       offline gateway still catches up.
     - Activity resume boots node; leaving screen lingers for `LINGER` (1 min) then stops node cleanly.
     - Active call runs `NodeService` (with `microphone` type) until call ends, then lingers.
   - Implement `onPushWake(source: PushWakeSource, urgency: PushWakeUrgency)`:
     - Ignore if app is already on screen (`session.windowFocused.value`) and node is `Running`.
     - If a wake window is already active, **extend** its deadline instead of spawning duplicate work.
     - Acquire wake hold:
       - **`PushWakeSource.FCM`:** start `NodeService` (`specialUse`, the P0 verdict; `shortService` is API 34+ only
         and gains nothing) directly inside the FCM high-priority exemption; boot node; hold for the measured sync
         window (P0: a waiting message ingested 4.9–6.4 s after the wake; extend while inbound messages/syncs arrive or
         a call is ringing!); stop service & node deterministically when window ends and no call/activity holds it.
       - **`PushWakeSource.UNIFIED_PUSH`:** **try** the same foreground wake hold (allowed on API 34+ when the
         distributor binds the connector's `RaiseToForegroundService`, or when the app is battery-exempt); on
         `ForegroundServiceStartNotAllowedException` enqueue an **expedited `OneTimeWorkRequest`** (`PushWakeWorker`,
         `OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST`, **`NetworkType.CONNECTED` constraint** — without it the
         work has no network in Doze; P0). The worker is idempotent, since WorkManager reruns an interrupted request.
     - No placeholder "New message" notification in Stage 1; `MessageNotifier` per-room replace prevents duplicates;
       `CallNotifier`/Telecom rings automatically once call presence arrives after sync.
3. **`NodeService` & `BootReceiver`:**
   - In `NodeService.onStartCommand`: return `START_NOT_STICKY` when running a `PUSH` wake hold or `PERIODIC` call; only
     `ALWAYS_ON` uses `START_STICKY`.
   - In `BootReceiver`: do **not** start `NodeService` in `PUSH` or `PERIODIC` mode (only `ALWAYS_ON`).

**Tests & verification:**
- Unit tests for `BackgroundRunner` wake hold state transitions (coalesced wakes extend window, wake ignored while
  focused, active call prevents stop, node stops cleanly at window end, UnifiedPush falls back to the expedited worker
  when the foreground-service start is refused).
- Emulator walkthrough: kill process (`am kill org.yapyap.debug`), send FCM wake (on Google APIs image) and UnifiedPush wake
  (on `foss` build with `ntfy`), verify node boots, syncs real message from loopback/Tor peer, posts notification, and
  stops cleanly after the window with no lingering service.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`.

**Exit criteria:** Process stays completely stopped when idle in `PUSH` mode; wakes reliably on both FCM and UnifiedPush,
delivers message & call alerts, and shuts down cleanly afterwards.

---

### Phase P8 — GUI settings (Gateway management + Mobile push controls)

**Status: done 2026-12-20**, except seeing the screens, which is the owner's (last item). What landed, and where it
differs from the plan below:

- **Desktop: Settings → Network → Push gateway** (`PushGatewayPane` and `PushGatewayController`,
  `gui/screens/settings`). It shows where `Capabilities.pushGateway` is set, the desktop. A phone's node runs only
  now and then, so Android and iOS don't show it.
  - **The status** is `runtime.push.localGatewayStatus`. A running gateway shows its Firebase project, whether VAPID
    is on, the wakes forwarded since start, and the last failure with its time.
  - **Off:** "Set up" under Firebase opens the setup form. "Turn on" under UnifiedPush only calls
    `enableVapidOnlyGateway` at once.
  - **Running:** "Change" opens the form with the identifiers this device publishes, read from its own `gateways`
    entry. A VAPID-only gateway shows "Set up" instead. The key file is never read back, so a change asks for it
    again; a new key of the same project replaces the key without a chain event (P5).
  - **Confirmations:** "Remove Firebase" and "Turn off" each ask first (`ConfirmDialog`), since the phones using the
    gateway lose a way to be woken.
  - **The setup form** (`YapFormDialog`, so a `YapModal`) has:
    - the four identifiers, and "Fill in from google-services.json", which takes its app for `org.yapyap`, else its
      first;
    - the service-account key, pasted into a masked one-line field or picked with "Choose file".
  - **Checks before sending:** under the key, the form names the key's project, says it isn't a key file, or says it
    belongs to another project. Save is enabled only with all four identifiers and a key of their project. A note says
    the key stays in this device's keyring.
  - **The core still checks everything (P5).** A refusal shows in the form, which stays open
    (`RefusalText.pushGateway`); an edit clears it. The identifiers are trimmed; the key is sent as given.
  - **The key is never printed:** `GatewayForm.toString` names only the project (the secrets standard).
  - **Read-only:** while the chain hasn't confirmed this device, the pane's actions are hidden (`LocalReadOnly`), as
    in the other panes.
  - **`pickTextFile`** (a new `expect` in `gui/platform/LocalFiles`) is the desktop's one-file picker: the portal or
    the AWT dialog, with a `.json` filter. It reads the whole file, up to `FirebaseFiles.MAX_FILE_BYTES` (64 KB, only
    against a large file picked by mistake). Android and iOS throw, as they do for other file actions they lack;
    neither shows the pane.
- **Android: the push rows** (`PushWakeRows`) under Settings → Notifications → In the background, while that is
  Push. It is an `expect` composable whose desktop and iOS actuals draw nothing, gated on
  `Capabilities.pushNotifications`, now true on Android. The "Push notifications — Soon" row is gone.
  - **Push wakes:** `AndroidPushManager.status` in words, with the gateway owner's name and the distributor's name
    from the launcher. It says one of:
    - woken through FCM by X's gateway, or through ntfy at the endpoint's host, such as `ntfy.sh` (and by X's
      gateway), or waiting for ntfy;
    - a restart needed to switch to another Firebase project;
    - no FCM gateway, no Play services, or no UnifiedPush app (none installed, or none picked);
    - a distributor's refusal (VAPID required, action required, network, internal);
    - a refused publish (`RefusalText.globalText`), or a failure.
  - **Push method** (Automatic, FCM, UnifiedPush) shows in the play build only. The foss build has only UnifiedPush,
    so it shows no such row, unless an FCM choice saved by the play build (same package, same key) must be undone.
  - **Push gateway:** "Automatic" and one radio row per gateway: the owner's avatar and name, the device's name, what
    it offers, and "In use".
    - With FCM in use the FCM gateways are listed. With UnifiedPush the VAPID ones are, and only when there is one,
      since UnifiedPush needs no gateway.
    - With FCM and no gateway, the empty state points to a desktop's Settings → Push gateway.
    - A picked gateway that was withdrawn shows as Automatic: the manager falls back, and the pick is kept.
  - **UnifiedPush app:** "Automatic" (the system's default, or the only one installed) and one row per installed
    distributor. With none installed, it says to install one, such as ntfy.
  - **Picking a distributor forgets its decline** (`AndroidPushManager.onDistributorPicked`). P6 never chose again a
    distributor that had unregistered from its own screens, "until the user picks it", but a pick in the prefs
    couldn't undo that.
  - **The battery exemption** ("Start at once in the background", Allow) is offered while UnifiedPush may be in use
    and the app has none. It opens Android's request, or Android's list where a phone has no request. `MainActivity`
    still asks for it only in the always-on mode.
  - **Coming back to the screen rereads** the installed distributors and the exemption, and the manager reconciles
    again (`recheck`). Without that, a distributor installed after the guidance was registered with only at the next
    node start or prefs change.
  - **One pure function**, `PushWakeSettings.of` (androidMain), decides which method, gateways and distributors
    show, so it is host-tested.
- **Shared:** `YapRadioRow` (`gui/components`) is a choice row with a radio mark and a 48 dp touch target;
  `AccountPickRow` is built on it now. The strings are in `strings_push.xml`, the refusals in `strings_copy.xml`.
- **Where it differs from the plan:**
  - The gateway picker has no online status (P5 dropped it). It shows the owner and "In use" instead.
  - There is no Off choice under Push: the Periodic mode is that.
  - The plan's "Enable Push Gateway (FCM + UnifiedPush VAPID)" is "Set up" under Firebase: setting up FCM makes the
    VAPID key too (P5).
- **Tests:**
  - `PushGatewayControllerTest` (18, commonTest) covers:
    - Nothing is sent for a malformed key, a key of another project, or a blank identifier.
    - A complete form sends trimmed identifiers and closes.
    - The core's `ProjectIdMismatch` stays in the open form, and an edit clears it.
    - A throw keeps the form and reports the failure; a second call while one runs is ignored.
    - Opening with the published identifiers leaves the key empty.
    - Filling from a google-services.json, and an unreadable one.
    - VAPID-only, and its refusal; Remove Firebase and Turn off after confirming, refused, and cancelled.
    - `toString` leaves the key out.
  - `FirebaseFilesTest` (6) covers the key check (a key, blank, seven malformed cases) and google-services.json (the
    release app among several, only another app, four files that aren't one).
  - `PushWakeSettingsTest` (13, androidHostTest) covers the methods per build, the lists per method and status, the
    in-use and picked marks, a withdrawn gateway and an uninstalled distributor as Automatic, the battery advice, and
    Off.
  - `AndroidPushManagerTest` +2 (27): a declined distributor that is picked is registered with again, and a
    distributor installed meanwhile is registered with on `recheck`.
  - `RefusalTextTest` +1 (`pushGateway`). On this host it fails with the rest of its class, `HeadlessException` (no
    display), as before P8.
  - `FakePushService` moved to commonTest (`gui/screens/settings`) and gained the gateway calls, for the controller
    and the manager alike.
- **The gate:** `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`.
  - Everything passes except this host's two known gaps:
    - `:core:verifyCommonMainYapYapDatabaseMigration` (the SQLite native);
    - `composeApp:jvmTest`, where 86 of 913 fail in the same 14 GUI classes as before, from AWT having no display:
      the 85 of earlier phases and the new `RefusalTextTest` case.
  - The governance gates pass: `GuiApiBoundaryTest`, `checkComposeStringValues`, `checkFossDependencies` and the
    lint of both flavors. `PublicApiSurfaceTest` and `ArchitectureTest` pass, up to date, since P8 changes nothing
    in `core`.
  - `composeApp:testAndroidHostTest`: 674, none failing. `:androidApp:assembleDebug` builds.
  - No release build: P8 adds no class loaded by name and no dependency.
- **Not done here; the owner's** (no emulator or display runs on this host):
  - **The desktop pane:** set a gateway up with a Firebase project, change its key, remove Firebase, turn it off,
    and turn on VAPID-only.
  - **The Android rows:** the play build with a gateway in the network, and the foss build with ntfy, including no
    distributor and a refused one.

**Goal.** Give desktop users a clean UI to run/advertise a Push Gateway, and mobile users clear controls for background
mode, gateway selection, and UnifiedPush distributor selection.

**Depends on:** P5, P7.

**Read first:**
- `.maister/docs/standards/frontend/components.md`
- `.maister/docs/standards/frontend/responsive.md`
- `.maister/docs/standards/frontend/resources.md`
- `.maister/docs/standards/frontend/state.md`
- `composeApp/src/commonMain/kotlin/org/yapyap/gui/screens/settings/SettingsModal.kt`

**Work:**
1. **Push Gateway settings (Desktop — and any `FULL_CLIENT` non-mobile node):**
   - Under Settings → Network / Push Gateway (or Relay section):
     - Status card (`Disabled` / `Active`, Firebase project ID if configured, VAPID enabled badge, wakes forwarded count,
       last error).
     - "Enable Push Gateway (FCM + UnifiedPush VAPID)" modal (`YapModal`): inputs for the 4 public Firebase client
       fields (or parse directly from pasted `google-services.json`!) + file picker / paste field for the Firebase
       service-account JSON (explicit UI note: *"Stored only in this device's OS keyring — never shared with the
       network"*).
     - "Enable VAPID-only Gateway (UnifiedPush / Sunup — no Google account)" one-click option.
     - "Disable & remove keys" action with confirmation.
2. **Mobile Push & Background settings (Android — `backgroundModeChoice()`):**
   - Background mode selector: **Push (recommended)**, **Periodic sync**, **Always on** — with honest battery/latency
     descriptions.
   - When `PUSH` is selected:
     - **Push method:** Auto / FCM (via network gateway; hidden in `foss` flavor) / UnifiedPush.
     - **FCM Gateway picker:** lists `OrchestratorRuntime.push.gateways` (showing owner display name, auto-selected
       badge; P5 dropped the online status, see its Status; clear empty state if no peer in the network is advertising a gateway yet).
     - **UnifiedPush section (both `play` and `foss`):** lists detected distributors (`ntfy`, `Sunup`, `NextPush`,
       `gCompat-UP`), registration status, clear guidance if no distributor is installed or if `Sunup` needs a
       VAPID-enabled gateway, and battery-optimization shortcut for reliable cold-wake syncing.
   - All interactive controls use `Modifier.yapTouchTarget()`, `YapModal`, and single-line Compose strings without `\'`,
     `\"`, or `%%`.

**Tests & verification:**
- Controller unit tests for gateway setup validation (`ProjectIdMismatch`, malformed JSON) and mobile push settings state.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest` (includes
  `checkComposeStringValues` and `GuiApiBoundaryTest`).

**Exit criteria:** Desktop can configure/advertise/disable a push gateway via GUI; Android `play` and `foss` builds show
clean, accurate push controls; all checks green.

---

### Phase P9 — Real-phone verification, Stage 2 decision & docs

**Status: the docs are done (2026-12-21). The real-phone matrix and the Stage 2 decision are the owner's**, per the
ground rule on real-phone runs and Firebase credentials (no emulator runs on this host, and the phone here is the
owner's). What landed, and what is left:

- **The docs match the code** (Work item 3):
  - `docs/guide.md`: §6 says a push wake is a latency optimization on top of both paths and never a delivery path,
    and that only user-visible content asks for one. §7 names the gateway's two keyring slots and what of them
    reaches the chain, and says tokens and endpoints are never printed. §8 says no wake has reached a real phone yet.
    §4's ownership table has listed `device_services` and `device_push_targets` since P1.
  - `docs/global events.md`: the wire shape of `SetDeviceServices` (kind 9: entry kind 1 `PushGateway`, kind 2
    reserved for `IceServer`, unknown kinds kept, the bounds), of `SetPushTarget` (kind 10: `Fcm` and `UnifiedPush`)
    and of `PushWake`'s authorization.
  - `.maister/docs/standards/global/design-constraints.md`: a new section, "Push gateways are optional and run by
    members", with the FCM and UnifiedPush trade-off. `global/documentation.md`'s not-done list says push is built
    and not yet measured on a phone.
  - `.maister/docs/project/architecture.md` lists the push services under External Integrations and push wakes in
    the delivery model. `vision.md` and `roadmap.md` give P9's state. `tech-stack.md` had nothing stale.
  - `docs/mobile/plan.md`: item 1's state, and Phase J now shares its nights with P9's battery comparison. Its build
    note "No Google Play Services" had been stale since P6, and its future list still had UnifiedPush; both are
    fixed. The `.maister/docs/INDEX.md` entry is updated too.
  - **No code changed.** On this tree `ArchitectureTest`, `PublicApiSurfaceTest`, `GuiApiBoundaryTest`,
    `checkComposeStringValues` and `checkFossDependencies` pass.
- **The matrix needs no new code.** Every build already logs each point a run is timed from, the release build
  included (its logcat keeps the core's debug lines). The desktop writes `logs/yapyap.log` in its data directory, in
  UTC with milliseconds. On the phone, read logcat with `-v UTC`.

  | Point | Where | Line |
  |---|---|---|
  | Sent | sender's `yapyap.log` | `[MESSAGE_APPENDED] Message appended to room DAG \| messageId=…`; a call: `[CALL_JOINED] Joined call` |
  | Wake out | sender's `yapyap.log` | `[PUSH_WAKE_SENT] Push wake sent to the gateway`, or `Push wake posted` (UnifiedPush without a gateway) |
  | Forwarded | gateway's `yapyap.log` | `[PUSH_WAKE_SENT] Push gateway forwarded a wake`; `PUSH_WAKE_DROPPED` or `PUSH_WAKE_FAILED` says why not |
  | Woken | phone, tag `YapYapPush` | `Push wake through FCM for a MESSAGE: SERVICE; delivered at high priority, sent at high` (UnifiedPush: `… through UnifiedPush for a MESSAGE: SERVICE` or `WORKER`) |
  | Cold start | phone, events buffer | `am_proc_start` for `org.yapyap`, just before the wake line when the process was gone |
  | Ingested | phone, tag `YapYap` | `[MESSAGE_INGESTED] Message ingested successfully \| messageId=…`; a call: `[CALL_PRESENCE_RECEIVED]` |
  | Notified | phone, events buffer | `notification_enqueue` for `org.yapyap`: the message's, or the ringing call's |
  | Doze | phone, events buffer | `device_idle`; deep idle is state 5 (`STATE_IDLE`) |

  `messageId` follows one message from the sender to the phone. "Wake to notification" is Notified minus Woken, on
  the phone's clock alone. "End to end" is Notified minus Sent, across two clocks set from the network.
- **Owner decisions before the run:**
  1. **FCM installation IDs or registration tokens** (P6's open item). The token flow is what is built and what P0
     tested. Moving to installation IDs changes `FcmClient` (to `message.fid`), `PlayFcmBridge` and the manifest
     flag, and needs a phone that shows a runtime-initialized default app registering an ID. P6 recommended moving
     once that is seen. Either way the matrix measures what is installed.
  2. **The Firebase project** needs an Android app for `org.yapyap`, the release package. The debug build
     (`org.yapyap.debug`) would need a second app in the project, and a gateway publishes one `applicationId` (the
     open item in the Research notes), so the FCM runs use the play release APK, as the matrix below does.
- **Runbook:**
  1. **Gateway.** Use a desktop running the app: no headless launcher exists (P5). Under Settings → Network → Push
     gateway, set it up with the project (P8). Its status shows Active, the project and VAPID on. Keep it online for
     the whole matrix.
  2. **Sender.** Use a second desktop, as in real use: its wake goes over Tor to the gateway. When the gateway itself
     sends, the wake goes straight to its own gateway service, so note which one sent.
  3. **Phones.** Install the release APK (`YapYap-<ver>-play-arm64-v8a.apk` on the Xiaomi, `-foss-` on GrapheneOS),
     onboard, and keep the background mode at Push (a new install's default). Notifications → Push reads "woken
     through FCM by …'s gateway", or "through ntfy at ntfy.sh". For Sunup through the network's VAPID gateway, pick
     that gateway under Push gateway: Automatic posts directly, and goes through a gateway only after a
     `VAPID_REQUIRED`. Note the model, the OS and its version.
  4. **Each run.** Run `adb logcat -G 16M` (the largest buffer the phone allows), then unplug: a phone on USB power
     never dozes. Turn the screen off. For deep idle, leave the phone still for 15 minutes or more. Send from the
     desktop and wait for the notification. Then plug in and run
     `adb logcat -d -v time -v year -v UTC -b main -b events -s YapYapPush YapYap notification_enqueue device_idle am_proc_start > <case>.log`,
     and copy the sender's and the gateway's `yapyap.log`. About 3 minutes after the wake,
     `adb shell dumpsys activity services org.yapyap` should list no `NodeService`.
  5. **Battery.** These are Phase J's nights ([`plan.md`](plan.md) item 4): one night always on (Phase J's own), one
     night in the push mode, with the desktop sending about hourly. Both nights use the same build. On the Xiaomi
     that is the play release APK, since FCM can't wake the debug build Phase J names (another package, above), so
     Phase J's `WOKE` lines come from logcat (`adb logcat -G 16M` before the night, as Phase J says for a release
     build). Each night starts with `dumpsys batterystats --reset` and ends with Phase J's dumps, for `org.yapyap`.
     Compare the drop per hour, the app's mAh and wakeups, the radio time and the number of wake lines.
- **The matrix** (to fill in; one row per run, repeated runs as more rows):

  | Case | Phone, OS | Build, path | Conditions | Handling | Wake → ingested | Wake → notified | End to end | Priority (delivered / sent) |
  |---|---|---|---|---|---|---|---|---|
  | Message, Wi-Fi | Xiaomi | play, FCM | cold, deep idle, screen off 15+ min | — | — | — | — | — |
  | Message, cellular | Xiaomi | play, FCM | cold, deep idle | — | — | — | — | — |
  | Call | Xiaomi | play, FCM | cold, deep idle | — | — | wake → ring: — | — | — |
  | Message | GrapheneOS | foss, ntfy direct | deep idle, no battery exemption | — | — | — | — | n/a |
  | Message | GrapheneOS | foss, ntfy direct | deep idle, battery exemption | — | — | — | — | n/a |
  | Message | GrapheneOS | foss, Sunup through the VAPID gateway | deep idle, no exemption | — | — | — | — | n/a |
  | Call | GrapheneOS | foss, ntfy direct | deep idle | — | — | wake → ring: — | — | n/a |

  Also to record:
  - **Xiaomi survival with nothing resident:** MIUI/HyperOS's Autostart off (its default for a sideloaded app) and
    on, and its battery saver at the default and at "No restrictions". Then swipe the app from recents and send. P0
    showed that a force stop drops wakes, so a swipe that force-stops shows as a wake line that never comes.
  - **FCM priority over a day** (Xiaomi): count `delivered at normal` against `high` in the `YapYapPush` lines,
    dumping the buffer a few times or keeping `adb logcat -s YapYapPush` running over wireless debugging. Every
    wake should read `delivered at high priority, sent at high`. A `normal` one means FCM lowered it, and it brings
    no foreground start (`WORKER`).
  - **GrapheneOS:** the number of `WORKER` lines with and without the battery exemption, where `WORKER` means Android
    refused the foreground start (the exception it throws is caught, and the wake held by the expedited worker).
  - **The minified release build sends a wake** (left by P4): the play and foss release APKs as senders, phone to
    phone, show `PUSH_WAKE_SENT` in logcat.
- **What the numbers decide** (each kept at its value until then, owner):
  - The wake window, `SYNC_WINDOW` = 3 minutes (P7), and whether to extend it while messages keep arriving; today a
    conversation that goes past the window costs another wake and boot.
  - The fallback cadence in the push mode, the periodic mode's 15 minutes (P7), from the battery nights.
  - The coalescing windows: the sender's `pushWakeMessageCoalesce` (30 s) and `pushWakeCallCoalesce` (5 s), and the
    gateway's `pushGatewayMessageCoalesce` (15 s) and `pushGatewayCallCoalesce` (3 s) (P4).
  - A `collapse_key` per urgency in `DefaultFcmClient`. FCM keeps at most 100 pending non-collapsible messages per
    device and drops them all past that (P4).
  - Whether existing always-on installs move to push (P7, [`plan.md`](plan.md)), and whether the push mode should
    ask for the battery exemption as always on does (P7, P8).
- **Stage 2 (a sealed envelope in the push): not decided; the owner decides after the matrix.** What it involves,
  from the code as built:
  - **The wire is ready.** `PushWake.sealedPayload` (at most 4096 bytes, `MAX_PUSH_SEALED_PAYLOAD_BYTES`) is decoded
    today and never set, so waiting costs no wire break (Settled Decision 7).
  - **Less fits than the field allows.** An FCM message is limited to 4 KB, and its data values are strings, so the
    sealed bytes go as base64. WebPush's one record holds 3993 bytes of plaintext (P3), and its JSON marker needs
    base64 too. Either way about 3 KB of sealed bytes fit. That bound is derived from the push services' limits,
    not configured (`architecture/config-and-limits.md`).
  - **It needs its own design on the phone.** The phone would open the envelope without the node's Tor: the
    database, the keyring and one ratchet step. The same message later arrives over Tor too. The envelope standard
    already ACKs a ratchet replay as a duplicate, but which path ingests the message, and how the phone avoids
    notifying twice, are open.
  - **What it gains:** a notification without waiting for Tor. On an emulator with Tor's state cached, P0 had the
    message 4.9–6.4 s after the wake; on cellular it is still unmeasured. iOS needs it later anyway (Settled
    Decision 7).
  - **What it costs:** the sealed content goes through Google or the distributor. It is end-to-end encrypted, but
    its size shows, where today's marker is fixed. It also adds a second ingest path on the phone. The sender
    already seals a message per device for the outbox, so the push could carry that envelope when it fits.
  - **Inputs from the matrix:** wake to notification on cellular in deep idle (Tor's boot), how often a wake is
    held by `WORKER` (expedited work can wait for quota or a network), and UnifiedPush without the battery
    exemption.

**Goal.** Measure real-world latency, reliability, and overnight battery on real hardware (including Xiaomi and
GrapheneOS), decide Stage 2, and update project documentation.

**Depends on:** P8 (owner-led hardware session, aligns with `plan.md` Phases I & J).

**Read first:**
- `.maister/docs/standards/global/documentation.md`
- `docs/mobile/plan.md` (Phases I & J instructions)

**Work:**
1. **Real-phone matrix (owner + logs):**
   - **Stock Android / Xiaomi (`play` release APK, FCM via user-run desktop/Pi gateway):**
     - Measure wake-to-notification (cold process, deep Doze, screen off 15+ min) and wake-to-ring (incoming voice call).
     - Inspect `RemoteMessage.priority` vs `originalPriority` over a full day to confirm zero FCM deprioritization.
     - Verify Xiaomi MIUI/HyperOS survival with no resident service.
     - Measure overnight battery (`dumpsys batterystats`) in `PUSH` mode vs `ALWAYS_ON`.
   - **GrapheneOS (`foss` release APK, UnifiedPush via `ntfy` direct and via `Sunup` + network VAPID gateway):**
     - Measure wake-to-notification and wake-to-ring latency in deep idle.
     - Confirm zero `ForegroundServiceStartNotAllowedException` with and without battery exemption.
2. **Stage 2 decision (sealed 4 KB envelope in push payload):**
   - Based on measured wake-to-notification / wake-to-ring times (especially Tor boot latency on cellular and UnifiedPush
     without battery exemption), decide whether to schedule Stage 2 (encrypting small envelopes into `PushWake.sealedPayload`
     so the phone notifies in milliseconds without booting Tor — also laying the foundation for iOS Notification Service
     Extensions in Phases 10–13).
3. **Documentation updates (same-change rule):**
   - Update `docs/guide.md` (§4 ownership table, §6 delivery/push, §8 status), `docs/global events.md`
     (`SetDeviceServices` with its kinds and the reserved ICE-server kind, `SetPushTarget`), `docs/mobile/plan.md`,
     `.maister/docs/standards/global/design-constraints.md` (document optional push gateways & Google/UnifiedPush
     trade-off), `.maister/docs/project/{architecture,tech-stack,vision,roadmap}.md`, and `.maister/docs/INDEX.md`.

**Exit criteria:** Measured numbers recorded; Stage 2 decision logged; all docs in sync with implemented code.

---

## Sources

- [FCM v1 migration](https://firebase.google.com/docs/cloud-messaging/migrate-v1)
- [FCM Android priority](https://firebase.google.com/docs/cloud-messaging/android/message-priority)
- [Android FGS background start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [APNs token auth](https://developer.apple.com/documentation/usernotifications/establishing-a-token-based-connection-to-apns)
- [Firebase pricing](https://firebase.google.com/pricing)
- [UnifiedPush specification & WebPush/VAPID](https://unifiedpush.org/developers/spec/server/)
- [RFC 8291 — Message Encryption for Web Push](https://datatracker.ietf.org/doc/html/rfc8291)
- [RFC 8292 — VAPID for Web Push](https://datatracker.ietf.org/doc/html/rfc8292)
