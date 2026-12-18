# Push notifications and proper process management

Status updated 2026-12-18 (architecture revised: user-run Stateless Blind Push Gateways + UnifiedPush fallback;
step-by-step plan ready for fresh contexts). Item 1 of [`plan.md`](plan.md).

Session-start prompt (paste with `N` filled in, e.g. `P0`..`P9`):

> Work on Phase P<N> of `docs/mobile/push-notifications.md`. Read its Architecture, Decisions, Ground rules, and Phase
> P<N> first. Follow `AGENTS.md` and `.maister/docs/INDEX.md`, read the standards named by the phase, keep all
> governance tests green, and update the phase status/notes in `docs/mobile/push-notifications.md` when done.

**Goal.** Stop relying on an always-running Android foreground service keeping Tor (and WebRTC) alive. Instead:

1. **User-run Stateless Blind Push Gateways (primary Android path, APNs-ready for iOS later):** any user running an
   always-on YapYap node (headless Raspberry Pi, VPS, or desktop) may enable the push-gateway role with their own
   Firebase project, keeping the service-account private key strictly local in that node's OS keyring (never on the
   chain, never shared with members) and advertising only the 4 public Firebase client identifiers on the global chain.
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
  distribution.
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
  - A **UnifiedPush broadcast** from an external distributor (even an FCM-backed distributor like `ntfy` Play Store or
    `gCompat-UP`) does **not** automatically pass Android's FCM FGS background-start exemption to `org.yapyap`. When
    woken by UnifiedPush, `org.yapyap` starts a foreground sync service only if battery optimizations are ignored (an
    explicit Android FGS exemption), and otherwise enqueues an **expedited `WorkManager`** request
    (`OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST`) so it never throws `ForegroundServiceStartNotAllowedException`.
  - **UnifiedPush VAPID (`RFC 8292`) & encryption (`RFC 8291`):** modern UnifiedPush uses WebPush `aes128gcm` encryption;
    some distributors (`Sunup` / Mozilla Autopush) reply `VAPID_REQUIRED` unless registration carries a P-256 VAPID public
    key. A YapYap push gateway automatically generates a local P-256 VAPID keypair (zero external account needed) and
    advertises its public key in `SetPushGateway`, enabling `Sunup` + sender-IP hiding. Distributors that do not require
    VAPID (`ntfy`, `NextPush`) also work directly peer-to-peer with zero gateway on the network.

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
   - `GlobalEventPayload.SetPushGateway` (kind 9): author device advertises (or withdraws) its public `FcmClientConfig`
     and/or `vapidPublicKey`. Multiple devices in one network may advertise independent gateways.
   - `GlobalEventPayload.SetPushTarget` (kind 10): author device publishes (or clears) its `PushTarget` (`Fcm` naming
     one chosen `gatewayDeviceId` + token, or `UnifiedPush` with WebPush endpoint + `p256dh` + `auth` + optional
     `gatewayDeviceId`).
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

- [ ] **P0** — Android spike (runtime Firebase without `google-services.json`, FGS exemption, UnifiedPush `ntfy`/`Sunup`)
- [ ] **P1** — Protocol wire types (`SetPushGateway`, `SetPushTarget`, `PushWake`), `KeySlot`, SQLDelight schema & migration
- [ ] **P2** — Global fold, identity projection, `DeviceDirectory` & `IdentityReader` views
- [ ] **P3** — Core HTTP push clients (`FcmClient` HTTP v1 + `WebPushClient` RFC 8291/VAPID)
- [ ] **P4** — Router push engine (`PushWakeDispatcher` + `PushGatewayService` + `SystemInboundHandler` hook)
- [ ] **P5** — Runtime API (`PushService`), `OrchestratorRuntime` wiring & headless relay CLI/config bootstrap
- [ ] **P6** — Android `play`/`foss` flavors, cold-start Firebase init, `YapFirebaseMessagingService` & UnifiedPush receiver
- [ ] **P7** — Android process management (`BackgroundMode.PUSH`, wake sync hold, non-sticky `NodeService`, `BootReceiver`)
- [ ] **P8** — GUI settings (Gateway setup/status on desktop; Push mode, gateway picker & UnifiedPush on Android)
- [ ] **P9** — Real-phone verification (Xiaomi + GrapheneOS), battery & Stage 2 decision, documentation updates

---

## Detailed Phase Plan

### Phase P0 — Spike (throwaway; Android + emulator / real phone)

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

**Goal.** Define the hand-written wire types, keyring slots, and database tables for push gateways, push targets, and
push wake packets.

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
2. **Global event kinds (`GlobalEventPayload.kt`):**
   - `GlobalEventKind.SET_PUSH_GATEWAY(9)` → `GlobalEventPayload.SetPushGateway(fcm: FcmClientConfig?, vapidPublicKey: ByteArray?, unknownExtensions: List<WireExtension> = emptyList())`
     (`vapidPublicKey` null or 65-byte uncompressed P-256 point; both null withdraws advertisement).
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
     - `device_push_gateways` (`device_id TEXT AS PeerId PRIMARY KEY REFERENCES devices(device_id)`, `fcm_project_id TEXT`,
       `fcm_app_id TEXT`, `fcm_api_key TEXT`, `fcm_sender_id TEXT`, `vapid_public_key BLOB`)
     - `device_push_targets` (`device_id TEXT AS PeerId PRIMARY KEY REFERENCES devices(device_id)`, `target_kind INTEGER NOT NULL`,
       `gateway_device_id TEXT AS PeerId`, `token_or_endpoint TEXT NOT NULL`, `p256dh_pub_key BLOB`, `auth_secret BLOB`)
   - Add targeted CRUD queries in `Identity.sq` and a numbered SQLDelight migration file (FKs off + `foreign_key_check`).

**Tests & verification:**
- Codec round-trip + malformed/over-bound negative tests for `SetPushGateway`, `SetPushTarget`, `PushTarget.Unknown`,
  `PushWake`.
- Migration test verifying upgrade from previous schema version passes `PRAGMA foreign_key_check`.
- Run `./gradlew -PenableAndroid=true :core:jvmTest :core:testAndroidHostTest`.

**Exit criteria:** All new wire types, keyring slots, and schema/migration compile and pass tests; `ArchitectureTest`
and `PublicApiSurfaceTest` green.

---

### Phase P2 — Global fold, identity projection, and read views

**Goal.** Fold `SetPushGateway` and `SetPushTarget` deterministically in the global control plane, commit them in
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
   - Mirror `SetSignedPreKey`'s exact authorization and seal rules for both `SetPushGateway` and `SetPushTarget`:
     - Author device is the subject (no target field).
     - Valid iff the author device is `ACTIVE` and unsealed at that fold position.
     - Last valid event in canonical order per device wins; `SetPushGateway(null, null)` clears the device's gateway
       entry; `SetPushTarget(null)` clears its push target; `PushTarget.Unknown` is stored as ignored/unsupported without
       breaking the chainable graph.
     - If a device (or its account) is later removed/banned, its projected gateway and push target are cleared in shadow
       state so banned devices can neither advertise gateways nor receive wakes.
   - Add `IdentityStateChange.PushGatewaysChanged` and `IdentityStateChange.PushTargetChanged` (or include in existing
     projector state changes) so UI and Android push manager react live.
2. **Projector commit (`IdentityWriter` / `DefaultIdentityStore`):**
   - Merge-commit `device_push_gateways` and `device_push_targets` inside the existing projector transaction without
     clobbering local-only columns (`events.md`: fold commit is a merge).
   - Add `publishSetPushGateway(...)` and `publishSetPushTarget(...)` helpers on `GlobalEventProjector` (same pattern as
     `SetSignedPreKey` / `UpdateAccountMetadata`).
3. **Read views:**
   - Extend `DeviceDirectory` (`routing/router/RoutingTypes.kt`):
     - `suspend fun getPushTarget(deviceId: PeerId): PushTarget?`
     - `suspend fun getPushGateway(deviceId: PeerId): PushGatewayConfig?`
   - Extend `IdentityReader` (`orchestrator/identity/`):
     - `suspend fun getAllActivePushGateways(): List<DevicePushGateway>`
     - `suspend fun getPushTargetForDevice(deviceId: PeerId): PushTarget?`

**Tests & verification:**
- Unit tests covering: canonical-order tiebreak (concurrent updates), clear/withdraw, banned device clears gateway and
  target, sealed/backdated event by banned device ignored, unauthorized/unresolvable author stays `PENDING`.
- Re-run the existing global-fold dynamics fuzzer tests unchanged to confirm zero regressions.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest`.

**Exit criteria:** Fold deterministically projects gateways and targets; read views wired; all global-fold + governance
tests green.

---

### Phase P3 — Core HTTP push clients (`FcmClient` + `WebPushClient`)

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
     - `PushGatewayView(deviceId: PeerId, ownerAccountId: AccountId, ownerDisplayName: String, fcm: FcmGatewayPublicConfig?, hasVapid: Boolean, vapidPublicKeyBase64Url: String?, online: Boolean)`
     - `LocalPushTargetView` (sealed: `None`, `Fcm(gatewayDeviceId, tokenPrefix)`, `UnifiedPush(endpointHost, gatewayDeviceId)`)
     - `LocalPushGatewayStatus` (sealed: `Disabled`, `Active(fcmProjectId: String?, hasVapid: Boolean, wakesForwarded: Long, lastError: PushGatewayErrorKind?)`)
     - `PushGatewayConfigRefusal` (sealed: `NotOnboarded`, `InvalidFcmConfig`, `InvalidServiceAccountJson`, `ProjectIdMismatch`, `KeyringUnavailable`, `PublishFailed(GlobalEventRefusal)`)
   - `PushService.kt` + `DefaultPushService.kt`:
     - `val gateways: StateFlow<List<PushGatewayView>>` (recomputed from `IdentityReader` + `Presence` + `GlobalEventProjector.stateChanges`)
     - `val localTarget: StateFlow<LocalPushTargetView>`
     - `val localGatewayStatus: StateFlow<LocalPushGatewayStatus>`
     - `suspend fun registerFcmTarget(gatewayDeviceId: PeerId, token: String): Outcome<GlobalEventRefusal>` (idempotent no-op if committed target already matches!)
     - `suspend fun registerUnifiedPushTarget(endpointUrl: String, p256dhPublicKey: ByteArray, authSecret: ByteArray, gatewayDeviceId: PeerId?): Outcome<GlobalEventRefusal>` (idempotent!)
     - `suspend fun clearPushTarget(): Outcome<GlobalEventRefusal>`
     - `suspend fun configureFcmGateway(projectId: String, applicationId: String, apiKey: String, gcmSenderId: String, serviceAccountJson: String): Outcome<PushGatewayConfigRefusal>` — parses/validates JSON & `project_id` match, writes `KeySlot.PushGatewayFcmServiceAccount`, ensures `KeySlot.PushGatewayVapidPrivate` exists, publishes `SetPushGateway`, refreshes gateway credentials.
     - `suspend fun enableVapidOnlyGateway(): Outcome<PushGatewayConfigRefusal>` — generates/loads `KeySlot.PushGatewayVapidPrivate`, publishes `SetPushGateway(fcm = null, vapidPublicKey = ...)`.
     - `suspend fun disableGateway(): Outcome<GlobalEventRefusal>` — publishes `SetPushGateway(null, null)`, removes both gateway keyring slots.
   - Add `public val push: PushService` to `OrchestratorRuntime` and wire `DefaultPushService` in `DefaultOrchestratorRuntime`.
   - Update `PublicApiSurfaceTest` whitelist (and `GuiApiBoundaryTest` only if any shared vocabulary outside `orchestrator.runtime.*` is needed).
2. **Headless relay support (`NodeMode.RELAY`):**
   - `NodeMode.RELAY` has `runtime == null`. Add a small `PushGatewayBootstrap` component in `NodeGraph` (runs in all
     modes) that checks on boot: if a one-time import config (e.g., `push-gateway-import.toml` / CLI flag passed to
     headless launcher) is present, imports the service-account JSON into the keyring, securely deletes the plaintext
     import file, and ensures the committed `SetPushGateway` matches local keyring credentials on startup. Document the
     exact headless Raspberry Pi setup flow.

**Tests & verification:**
- `DefaultPushServiceTest`: idempotent re-registration does not append duplicate global events; mismatched `project_id`
  refused cleanly without touching keyring; disable clears keyring + publishes withdrawal; `gateways` flow updates on
  fold changes.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`.

**Exit criteria:** Full runtime API + headless bootstrap green; `PublicApiSurfaceTest` and `GuiApiBoundaryTest` green.

---

### Phase P6 — Android `play`/`foss` flavors, cold-start FCM init & UnifiedPush receiver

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
     - `suspend fun registerFcm(config: FcmGatewayPublicConfig): Result<String>` (caches 4 public fields in
       `push-fcm-config.json`, initializes/switches `[DEFAULT]` `FirebaseApp`, fetches token)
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
   - `YapUnifiedPushReceiver : MessagingReceiver()` declared in main manifest (`exported="true"` with UnifiedPush
     intent filters per connector 3.3.6 docs):
     - `onNewEndpoint(context, endpoint, instance)`: extract `endpoint.url`, `pubKeySet.pubKey`, `pubKeySet.auth` and
       store/publish `registerUnifiedPushTarget(...)`.
     - `onRegistrationFailed(context, reason, instance)`: if `reason == FailedReason.VAPID_REQUIRED`, check for an
       advertised network gateway with `hasVapid == true` and retry registration once with that gateway's
       `vapidPublicKey`; otherwise surface error state to settings UI.
     - `onUnregistered(context, instance)`: clear local UnifiedPush registration and call `clearPushTarget()`.
     - `onMessage(context, message, instance)`: decrypt RFC 8291 payload if needed (or parse wake marker), call
       `app.onPushWake(PushWakeSource.UNIFIED_PUSH, urgency)`.
5. **`AndroidPushManager` (controller in `composeApp/src/androidMain/`):**
   - Collects `OrchestratorRuntime.push.gateways` + saved Android push prefs (`PushProviderChoice`: `AUTO`, `FCM`,
     `UNIFIED_PUSH`, `OFF`, preferred `gatewayDeviceId`, preferred UnifiedPush distributor).
   - Automatically reconciles registration when the node reaches `Running`, when the chosen gateway withdraws its
     advertisement (switches to next available gateway or surfaces warning), or when a pending `onNewToken` arrived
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
       - **`PushWakeSource.FCM`:** start short-lived wake foreground service (using `shortService` or `NodeService` per
         P0 verdict) directly inside the FCM high-priority exemption; boot node; hold for measured sync window (extend
         while inbound messages/syncs arrive or a call is ringing!); stop service & node deterministically when window
         ends and no call/activity holds it.
       - **`PushWakeSource.UNIFIED_PUSH`:** if app has battery-optimization exemption (`isIgnoringBatteryOptimizations`),
         take the same foreground wake hold; otherwise enqueue an **expedited `OneTimeWorkRequest`** (`PushWakeWorker`,
         `OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST`) so Android 12+ never throws
         `ForegroundServiceStartNotAllowedException`.
     - No placeholder "New message" notification in Stage 1; `MessageNotifier` per-room replace prevents duplicates;
       `CallNotifier`/Telecom rings automatically once call presence arrives after sync.
3. **`NodeService` & `BootReceiver`:**
   - In `NodeService.onStartCommand`: return `START_NOT_STICKY` when running a `PUSH` wake hold or `PERIODIC` call; only
     `ALWAYS_ON` uses `START_STICKY`.
   - In `BootReceiver`: do **not** start `NodeService` in `PUSH` or `PERIODIC` mode (only `ALWAYS_ON`).

**Tests & verification:**
- Unit tests for `BackgroundRunner` wake hold state transitions (coalesced wakes extend window, wake ignored while
  focused, active call prevents stop, node stops cleanly at window end, UnifiedPush falls back to expedited worker when
  not battery-exempt).
- Emulator walkthrough: kill process (`am kill org.yapyap`), send FCM wake (on Google APIs image) and UnifiedPush wake
  (on `foss` build with `ntfy`), verify node boots, syncs real message from loopback/Tor peer, posts notification, and
  stops cleanly after the window with no lingering service.
- Run `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`.

**Exit criteria:** Process stays completely stopped when idle in `PUSH` mode; wakes reliably on both FCM and UnifiedPush,
delivers message & call alerts, and shuts down cleanly afterwards.

---

### Phase P8 — GUI settings (Gateway management + Mobile push controls)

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
     - **FCM Gateway picker:** lists `OrchestratorRuntime.push.gateways` (showing owner display name, online status,
       auto-selected badge; clear empty state if no peer in the network is advertising a gateway yet).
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
   - Update `docs/guide.md` (§4 ownership table, §6 delivery/push, §8 status), `docs/global events.md` (`SetPushGateway`,
     `SetPushTarget`), `docs/mobile/plan.md`, `.maister/docs/standards/global/design-constraints.md` (document optional
     push gateways & Google/UnifiedPush trade-off), `.maister/docs/project/{architecture,tech-stack,vision,roadmap}.md`,
     and `.maister/docs/INDEX.md`.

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
