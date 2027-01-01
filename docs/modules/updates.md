# Updates and network settings

Status: design settled with the owner on 2026-12-21; phases in §6. Branch `headless`. It replaces the
in-band config path drawn in `docs/update config diagram.mmd` (config events over Tor, a self-swapping relay watchdog),
which is deleted with the first phase.

Two things every deployment needs before relays run unattended: the values the whole network must agree on come from a
place the network's admins control and that YapYap itself can never break, and every install learns about new releases
and, where the platform allows it, installs them.

## 1. Decisions

1. **Network settings come over HTTP, never over the chain.** A value on the global chain that stops messages from being
   received could never be corrected, because the correction would be a message. An HTTP file can always be fixed by
   whoever controls it. The values tolerate devices disagreeing for a while (until each one refetches).
2. **TLS is the only trust.** No signature on the file. A network's owner controls its file by forking the YapYap
   repository and keeping the fork's collaborators to the network's admins; a fork does not follow upstream until its
   owner syncs it, so new upstream defaults reach a network only when its owner accepts them.
3. **Nothing on the fetch path is a network value.** Tor, the fetcher and the policy loader read only internal config
   and constants (§3), so no policy can stop its own replacement from arriving.
4. **Every network value has bounds in the build.** A file with a value outside them, or one breaking a
   `ConfigInvariants` relation, is rejected whole and the last accepted policy stays.
5. **The network overrides the user, never the reverse.** A network field the policy sets is locked to the policy's
   value. For a network field the policy leaves out, or every network field while the device has no policy, a value
   the user wrote into `userSettings.toml` applies over the build's default. The app shows network fields but never
   edits them: changing one is possible, not encouraged. Only user fields are the user's alone. The one user-side way out is choosing
   the file itself (`networkPolicyUrl`, §2.2), for when an admin loses it.
6. **Updates use each platform's own mechanism.** Linux installs come from our dnf and apt repositories (Fedora is the
   main desktop platform; Discover and `dnf upgrade` update YapYap like any package). Windows downloads and runs the new
   MSI from inside the app, and Android the APK of a GitHub release; an app from a store is the store's to update. macOS
   (not notarized) only says that a version is out. No Conveyor: it has no
   RPM output, and without paid certificates its Windows and macOS updates need the same manual steps.
7. **Relays are packages, not containers**, on Pi-Zero-class boards with 2 GB: a `.deb` and an `.rpm` with the systemd
   unit, updated from the same repositories by a timer the package ships. The Home Assistant add-on stays for HA hosts.
8. **A relay's own settings stay with its owner** (`userSettings.toml` and `services.toml` over ssh). There is no remote configuration of a
   device; network values are the admins' only lever.

## 2. Network settings

### 2.1 The policy file

- `network.toml` in the repository root, published by GitHub Pages (`https://<owner>.github.io/YapYap/network.toml`;
  a fork publishes its own). The raw URL works too; never the GitHub API, which allows 60 unauthenticated requests an
  hour per IP, shared by everyone on a Tor exit.
- Flat TOML: `schema = 1` and one key per network field, keyed by its settings id (§3). Keys a device does not know are
  ignored (a newer release's values). A key it knows that is missing takes the build's default. Example:

  ```toml
  schema = 1
  messageLifetime = "2d"
  fileTransferTtl = "2d"
  supersededSessionRetention = "3d"
  smallFileMaxBytes = 10485760
  ```
- A `schema` this build does not know rejects the file (a future format change, not a new key).

### 2.2 Which URL a device fetches

In order:

1. The `networkPolicyUrl` user setting, when set: the escape hatch, and how a device joins a forked file before an admin
   publishes it. It chooses the file, never individual values.
2. The network's URL, published by an admin on the global chain: `GlobalEventPayload.SetNetworkPolicySource(url)`,
   valid iff its author holds the admin role at its fold position, last valid event in canonical order wins, an empty
   url returns to the default. It cannot stop delivery: a URL that does not answer leaves the cached policy in force.
   The projector publishes it on every commit as `GlobalEventProjector.networkPolicySource` (no table: the fold runs
   from the chain at every start), and the loader fetches nothing without a user url until the first fold, so a
   forked network's device never takes the upstream file at start.
3. The upstream default, a build constant.

The admin GUI gets a field for the URL (settings → network, admins only) and shows what every device shows: the URL in
use, when it was last fetched, and the last rejection with its reason.

### 2.3 Fetching and applying

- **Over Tor.** The fetch goes through the embedded Tor's SOCKS port (`KmpTorBackend` already reads it), so it never
  shows GitHub a member's address. Until Tor is up the device runs on the cache; there is no clearnet fallback.
- **The fetcher is a platform primitive** (`wiring/torFetcher`, an `expect fun`, guide §5: it needs no runtime
  input and tests hand the loader their own): on both JVMs a plain `HttpURLConnection` over a SOCKS `Proxy` (no new
  library: ktor's Java engine has no SOCKS support), on iOS a stub until iOS's factory is real. It takes a URL, the
  SOCKS port, a byte limit and a timeout and returns the body or a typed failure.
- **Cadence:** once Tor is online after start, then every `networkPolicyRefreshInterval` (internal config), and at once
  when the source URL changes. A failed fetch (timeout, 4xx/5xx, 429 from a blocked exit) keeps the current policy and
  retries at the next tick.
- **Applying:** parse, bound-check every field, derive the whole `RuntimeConfig` (defaults, then the user's values, then
  the policy's, so the policy wins on every field it sets) and run `ConfigInvariants`; any failure rejects the file
  whole. An accepted file goes to `ConfigStore.applyNetwork` and is
  cached in `state.toml`, so the next start begins with it before any fetch. `applyNetwork` already ignores ids that are
  not `NETWORK` fields, so a file can never set a user or internal value.
- **Editing:** `ConfigStore.updateUser` takes `USER` fields only, and the settings show every `NETWORK` field
  read-only. A user who wants another value edits `userSettings.toml` by hand; once a policy sets the field, that value
  stays in the file but is overridden, and the setting says the network set it.
- **Live values:** every network field must be read where it is used, through the config `StateFlow`, never captured at
  construction. The audit phase (§6, U1) checks each one.

### 2.4 Where it lives

- `wiring`: the policy loader (fetch, parse, bounds, invariants, cache, `applyNetwork`), beside `ConfigStore`, started
  by `NodeGraph` after the router. It reads the chain's URL from the global projector's `networkPolicySource`.
- The status (URL, last fetch, last rejection) is exposed to the GUI through the existing config runtime service.

## 3. Every config value, and where it goes

Classes:

- **N, network:** set by the policy when it has the key; otherwise a value the user wrote into `userSettings.toml`, or the
  build's default (§1.5). Shown in the app, never edited there. The build carries its bounds. Everything that shapes how the network performs and may need tuning
  goes here: cadences, retry delays, timeouts that decide when a peer counts as gone, and windows between devices.
- **U, user:** a setting only this device's user decides, shown in settings.
- **I, internal:** a plain config field (kind 4, local mechanics): this device's own pacing and resource use, with no
  effect on other devices worth tuning. It exists so the code has no invented constant and changes only with a release.
  Not in the settings and not in the policy file.
- **C, protocol constant:** must be the same on every device of every network; moves out of config into code (kind 1).
- **B, boot input:** chosen by the platform factory or the launcher before the config store exists.

Two rules shape the N list beyond tuning:

- **Relations between two devices' values are N on both sides.** A sender's value that a receiver's value must exceed
  (or hold) can only be kept true by one source: `maxInFlightChunks` and `maxStagedBytes`, `chunkAckTimeout` and
  `fileStallTimeout`, `largeFileStreamWindowBytes` and `fileCheckpointBytes`, the content lifetimes and crypto's
  retentions, Tor's `sessionKeepaliveInterval` and `sessionIdleTimeout`. `ConfigInvariants` checks each relation on the
  merged config.
- **Nothing on the policy fetch path is N** (§1.3): Tor's start-up, SOCKS, probe and supervisor values stay I, so a
  policy can never stop its own replacement from arriving.

"Now" is the current registration (`wiring/Settings.kt`); "—" means a plain field today.

### RouterConfig

| Field                                                                                                                                                                                                                                           | Now | Agreed | Why                                                                                                                                                                                        |
|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----|--------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `binaryEnvelopeLifetime` (`messageLifetime`), `fileTransferTtl`                                                                                                                                                                                 | N/— | N      | content lifetimes the receivers enforce; they size every relay's storage                                                                                                                   |
| `dedupRetention`                                                                                                                                                                                                                                | N   | N      | must outlast the content lifetimes                                                                                                                                                         |
| `smallFileMaxBytes`                                                                                                                                                                                                                             | N   | N      | small/large boundary the receivers enforce                                                                                                                                                 |
| `ackLifetime`                                                                                                                                                                                                                                   | U   | **N**  | an ACK's wire lifetime and the retry after it: delivery tuning, not a user's choice                                                                                                        |
| retry loop: `fastRetryBudget`, `torRetryDelay`, `webRtcRetryDelay`, `standbyRetryDelay`, `onionRefreshRetryDelay`                                                                                                                               | —   | **N**  | how hard every device retries against every peer                                                                                                                                           |
| `relayBackupAfter`                                                                                                                                                                                                                              | —   | **N**  | when relays get copies: relay load against latency                                                                                                                                         |
| relay selection: `maxRelays`, `relayTargetSuccessProbability`, `minRelayScore`                                                                                                                                                                  | —   | **N**  | the redundancy the network asks of its relays                                                                                                                                              |
| availability: `pingInterval`, `sweepInterval`, `reliabilityHalfLife`                                                                                                                                                                            | —   | **N**  | ping traffic and the availability score everyone's relay choice reads; `sweepInterval` several times `pingInterval` (a new invariant)                                                      |
| Tor links: `torLinkRetryDelay`, `torLinkMaxRetryDelay`                                                                                                                                                                                          | —   | **N**  | dial pressure on peers that are down                                                                                                                                                       |
| WebRTC links: `proactiveSessionFreshness`, `proactiveSessionRetryDelay`, `webrtcLinkMaxRetryDelay`                                                                                                                                              | —   | **N**  | each open costs the peer Tor signaling and ICE                                                                                                                                             |
| `linkKeeperStableLinkAfter`, `linkKeeperRetryJitter`                                                                                                                                                                                            | —   | **N**  | flap backoff and retry spreading across peers                                                                                                                                              |
| sync: `syncAttemptTimeout`                                                                                                                                                                                                                      | —   | **N**  | when the next candidate device is asked                                                                                                                                                    |
| `dispositionSendBudget`                                                                                                                                                                                                                         | —   | **N**  | how long ACK/NACK dials back to senders are tried                                                                                                                                          |
| files: `filePullDelay`, `fileChunkRetryDelay`, `filePullAttemptTimeout`, `fileRequestWaitTimeout`, `chunkAckTimeout`                                                                                                                            | —   | **N**  | push window, retries and the gone signal that triggers relay deposits                                                                                                                      |
| files: `maxInFlightChunks`, `largeFileStreamWindowBytes`                                                                                                                                                                                        | —   | **N**  | sender windows the receiver's buffers must hold (two-device relations)                                                                                                                     |
| `fileRelayIdleTtl`                                                                                                                                                                                                                              | —   | **N**  | how long a relay holds quota for a partial deposit                                                                                                                                         |
| `relayForOthers`, `relayStoragePledgeBytes`                                                                                                                                                                                                     | U   | U      | the HEADLESS pledge default is still for the owner to pick (headless plan §7)                                                                                                              |
| `fileRelayShare`                                                                                                                                                                                                                                | —   | I      |                                                                                                                                                                                            |
| `bootstrapIntroLifetime`                                                                                                                                                                                                                        | —   | I      | a replay bound on onboarding secrets: a security property, changes with a release                                                                                                          |
| `maxBillableGap`                                                                                                                                                                                                                                | —   | I      | an edge clamp of the score, not a tuning                                                                                                                                                   |
| `retryLoopMaxIdlePoll`, `noLinkRecheckDelay`, `linkKeeperRecheckInterval`, `linkKeeperMinWait`, `sessionAwaitReopenDelay`                                                                                                                       | —   | I      | safety-net polls; events drive the real work                                                                                                                                               |
| concurrency: `outboxMaxInFlight`, `outboxMaxInFlightPerTarget`, `torLinkMaxConcurrentOpens`, `webrtcLinkMaxConcurrentOpens`, `dispositionMaxInFlight`, `maxConcurrentLargeFiles`, `maxLargeFileServesPerPeer`                                   | —   | I      | this device's own resources                                                                                                                                                                |
| `linkPreference`, `torLinkOpenTimeout`, `sessionAwaitTimeout`, `largeFileSessionOpenTimeout`, `fileSweepInterval`, `largeFileAnswerGrace`, `largeFilePacingDelay`, `largeFileDeferRetry`, `largeFileParkedPoll`, `largeFileBufferedResumeBytes` | —   | I      | local pacing (the WebRTC answer timeout relation stays in `ConfigInvariants`)                                                                                                              |
| `callStatsInterval`, `callInputLevelInterval`                                                                                                                                                                                                   | —   | I      |                                                                                                                                                                                            |
| `candidateRetryDelay`, `candidateMaxRetryDelay`, `signalLifetime`, `initialReliability` | — | **N** | retry pacing toward other devices, a signal's wire lifetime and the score relay choice starts from |
| `logOffTimeout`, `transferTicksPerSweep`, `candidateDuePage`                                                                                                                                                                                    | —   | I      | local pacing                                                                                                                                                                               |
| push wakes: `pushDesktopAckWait`, `pushWakeMessageAttemptTimeout`, `pushWakeCallAttemptTimeout`, `pushWakeMessageArrivalWait`, `pushWakeCallArrivalWait`, `pushWakeMinPushes`, `pushWakeCallRetryDelay` | — | **N** | how fast a sender moves on between other members' providers |
| own devices: `ownDeviceGrace`, `ownDeviceDeclinesKept`, `ownDeviceRetryDelay` (`deviceStateRetryDelay` in `RouterConfig`) | — | **N** | how long one device's silence counts for another of the account; declines are kept at least `callRingWindow` (`ConfigInvariants`) |
| shown status: `statusLeaveDelay`, `statusLinkGrace`, `statusSilenceWait` | — | **N** | how long what a device said of its user still counts for others |
| `closingHandOverBudget` | — | I | how long this device's close waits for relays and push providers |
| `deviceStateReorderSpan`, `unwakeableAfter`, `unwakeableRecheck` | — | I | an edge clamp, when a notice appears, and a safety-net poll |
| push gateway: `pushGatewayCoalesce`, `pushGatewaySendTimeout`, `pushGatewayMaxInFlight` | — | I | how this device pushes for others |
| `forwardUnifiedPush` | U | U | whether this device posts to other members' push servers, which see its address |

### OrchestratorConfig

| Field                                                                                                                                                                                                                                                                    | Now | Agreed | Why                                                                                                                        |
|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----|--------|----------------------------------------------------------------------------------------------------------------------------|
| `metadataBudgetBytes`, `spaceOfferLifetime`                                                                                                                                                                                                                              | N   | N      | every device trims and expires alike                                                                                       |
| `syncGracePeriod` (`gracePeriod`)                                                                                                                                                                                                                                        | U   | **N**  | sync timing: how soon a missing message is chased                                                                          |
| `fileStallTimeout`, `maxStagedBytes`, `fileCheckpointBytes`                                                                                                                                                                                                              | —   | **N**  | receiver sides of the two-device file relations                                                                            |
| `syncMaxMessages`                                                                                                                                                                                                                                                        | —   | **N**  | a sync response's page size: round trips against packet size                                                               |
| `removalRePushBackoff`, `historyPushMax`                                                                                                                                                                                                                                 | —   | **N**  | repair and history-push load on the network                                                                                |
| `typingIndicatorInterval`, `callPresenceInterval`                                                                                                                                                                                                                        | —   | **N**  | traffic per typing user and per call; receivers derive their expiry from their own value, so one source keeps them in step |
| `autoDownloadMaxBytes`                                                                                                                                                                                                                                                   | U   | U      | the user's attention and disk                                                                                              |
| `singleDevicePerCall`                                                                                                                                                                                                                                                    | —   | **U**  | a real preference (two devices in one room feed back; on by default)                                                       |
| `callRingWindow` | — | **N** | caller and receivers each end the ringing by their own value, so one source keeps them in step; at most `ownDeviceDeclinesKept` (`ConfigInvariants`) |
| `syncMaxKnownIds`                                                                                                                                                                                                                                                        | —   | I      | a DoS bound on forged requests, not a tuning                                                                               |
| `onboardingSessionLifetime`                                                                                                                                                                                                                                              | —   | I      | tied to `bootstrapIntroLifetime`                                                                                           |
| `callExpiryTick`, `fileSweepInterval`, `maxConcurrentImports`, `fileHashRetryLimit`, `fileCheckpointInterval`, `maintenanceInterval`, `reconcileGrace`, `staleCauseWait`, `maxSpaceOffersPerInviter`, `maxSpaceOffersTotal` | —   | I      | local                                                                                                                      |
| `callPresenceExpiryFactor`, `deliveryMaxPendingChecked`, `deliveryMaxWalk`, `deliveryClockSkewSlack`                                                                                                                                                                     | —   | I      | how this device judges presence and bounds its delivery walk                                                               |
| `unreadMaxWalk`, `unreadRecountDelay`, `readStateSendDelay` | — | I | how this device bounds its unread walk, and when it tells the account's other devices what was read |
| `notifyMyPhone`, `handOverOnQuit` | **U** (new) | U | when this desktop gets the user's own phones woken ([push-notifications.md](mobile/push-notifications.md) §5.3); shown in Notifications on a desktop |

### CryptoSessionConfig

| Field                                                                   | Now | Agreed | Why                                                                                                                                  |
|-------------------------------------------------------------------------|-----|--------|--------------------------------------------------------------------------------------------------------------------------------------|
| `supersededSessionRetention`, `retiredSignedPreKeyRetention`            | —   | **N**  | must exceed the content lifetimes (`ConfigInvariants`); a policy raising a lifetime raises these in the same file, or it is rejected |
| `signedPreKeyRotation`                                                  | —   | I      | a security cadence; changes with a release                                                                                           |
| `canonicalIdleSupersede`, `sessionRestartCooldown`, `supersedeRogueSessionsAfterSimultaneousInit` | —   | I      |                                                                                                                                      |

### TorBackendConfig

| Field                                                                                                                                                                                                                                                                          | Now | Agreed | Why                                                                                                                                       |
|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----|--------|-------------------------------------------------------------------------------------------------------------------------------------------|
| `maxPayloadBytes`                                                                                                                                                                                                                                                              | —   | **C**  | the frame limit every size is chained from (`wiring/MessageLimits`, `FileLimits`); peers with different values refuse each other's frames |
| `defaultTorPort`                                                                                                                                                                                                                                                               | —   | **C**  | the onion's virtual port every peer dials                                                                                                 |
| sessions: `sessionKeepaliveInterval`, `sessionIdleTimeout`, `sessionResponseTimeout`, `transientLinkIdleTimeout`                                                                                                                                                               | —   | **N**  | keepalive traffic and when a silent peer counts as gone; idle must exceed the peer's keepalive                                            |
| `sessionDialBudget`, `sessionAcceptTimeout`, `sessionWriteTimeout`, `sessionLivenessChecksPerInterval`, `sessionSendAttempts`, inbound bounds                                                                                                                                  | —   | I      |                                                                                                                                           |
| start-up, SOCKS, probe, supervisor (`startupTimeout`, `socks*`, `probe*`, `descriptorFetchStall*`, `onionLookupRefreshMinInterval`, `uploadGracePeriod`, `publishTimeout`, `bootstrapStallTimeout`, `recovery*`, `guardResetMinInterval`, `reachabilityRecheck*`, `networkRefreshRetryDelay`, `networkRefreshRetries`) | —   | I      | the policy fetch path (§1.3)                                                                                                              |

### WebRtcBackendConfig

| Field                                                                          | Now | Agreed | Why                                                                                                |
|--------------------------------------------------------------------------------|-----|--------|----------------------------------------------------------------------------------------------------|
| `iceServers` (the fallback STUN list)                                          | —   | **N**  | today Google's servers; a network can replace them (devices' offered servers still come first, H7) |
| `maxPayloadBytes`                                                              | —   | **C**  | the measured SCTP message limit, chained into the file sizes like Tor's                            |
| `orderedDataChannel`, `maxRetransmits`, `maxPacketLifeTimeMs`                  | —   | **C**  | the protocol assumes an ordered, reliable channel; verify nothing else sets them before moving     |
| `answerTimeout`, `disconnectedGrace`                                           | —   | **N**  | when a silent offer or a dropped connection is given up, on both peers                             |
| `channelOpenTimeout`, `drainChannelTimeout`, `earlyIce*`, `reachabilityProbe*` | —   | I      |                                                                                                    |
| `eventReplayDepth`, `bufferedAmountRecheck`, `minVideoBitrateBps`              | —   | I      | local                                                                                              |

### Other

| Field                                                                        | Agreed      | Why                                              |
|------------------------------------------------------------------------------|-------------|--------------------------------------------------|
| `MediaConfig` (all)                                                          | I           | already documented as local mechanics            |
| `BootConfig` (`mode`, `localDeviceType`)                                     | B           |                                                  |
| `LogConfig` (level, size, files, output)                                     | B           | headless plan §8                                 |
| `networkPolicyUrl`                                                           | **U** (new) | §2.2                                             |
| `NetworkPolicyConfig` (refresh, retry, timeout, size), `updateCheckInterval` | **I** (new) | on the fetch path (§2.3, §4.1)                   |
| `NetworkMonitorConfig` (all)                                                 | **I** (new) | one monitor per process, outside `RuntimeConfig` |

Settings a user sees: the user fields (`relayForOthers`, `relayStoragePledgeBytes`, `forwardUnifiedPush`, `autoDownloadMaxBytes`,
`singleDevicePerCall`, `notifyMyPhone`, `handOverOnQuit`, the three ICE server fields, `networkPolicyUrl`), then the network fields, read-only, with
"Set by your network" on those the policy sets. All of them are in the Advanced pane, grouped by topic,
except the "My phone" group (`SettingGroups.MY_PHONE`), which a desktop shows in Notifications.

Bounds for the N fields are the owner's call (the measured-values rule), set in U1; the lower bounds of the lifetimes
follow from the invariants.

## 4. Updates

### 4.1 The release feed

- The Pages workflow publishes, once every asset of a release is uploaded, a `release.json` to the Pages site: the version, the
  release URL, and per platform and architecture the asset URL and its SHA-256. The site also hosts the dnf and apt
  repositories (§4.2, §4.4).
- A GitHub release carries whatever was built, even when one build failed; rerunning that build adds its files. The
  feed and the repositories wait for all of them.
- A beta's tag (`v1.2.3-beta4`; `v1.2.3-beta` is beta 1; any other suffix fails the build) publishes a GitHub
  pre-release: `release.json`, the release repositories, the relay image's `latest` tag and the Home Assistant add-on all
  ignore it (its image is `1.2.3-beta4`), so only who asked for betas (below) is offered one. It ranks below the release it is named
  for, so whoever runs it is offered 1.2.3. Each package says so in its own way (`settings.gradle.kts` reads the
  version, `tools/release/app-version.sh` the tag):

  | Where                                  | `1.2.3-beta4` | `1.2.3`   | `1.2.3-beta4-nightly20270131` |
  |----------------------------------------|---------------|-----------|-------------------------------|
  | The app and the update check           | `1.2.3-beta4` | `1.2.3`   | `1.2.3-beta4-nightly20270131` |
  | RPM and `.deb`                         | `1.2.3~beta4` | `1.2.3`   | `1.2.3~beta4+20270131` (RPM)  |
  | MSI and exe (three plain numbers only) | `1.2.304`     | `1.2.399` | `1.2.10395`                   |
  | Android's `versionCode`, before the ABI| `1020304`     | `1020399` | `1020304`                     |

  Windows' list of installed apps therefore shows `1.2.399`; the files are named for the release. A dmg carries
  `1.2.3` either way, since macOS compares nothing.
- **The nightly build** (`nightly-build.yml`, 2:43 UTC, not when `master` is unchanged) publishes the desktop and Android
  packages of `master` as one pre-release with the tag `nightly`, which each night replaces once the new files are all
  up. It has no relay, and no dmg when GitHub has no Intel Mac. Nobody is offered it, like a beta.
    - Its version is the newest tag behind it with the date (`tools/release/nightly-version.sh`), so it ranks after that
      tag and before the next: the next beta, release or nightly installs over it, and it is offered the next release.
    - Android accepts another build with the same `versionCode`. The MSI's last number counts days from 10000 on, above
      every release's: jpackage's installer replaces a higher version too, but Windows refuses a second package of the
      installed version. (Read from jpackage's source, not yet tried on Windows.)
- **Betas on request.** The site has a second feed, `release-beta.json`, which names the newest beta, or the release once
  that is newer. The setting *Get beta versions* (`betaVersions`, off, per device, absent in the F-Droid build) makes the
  app read that one instead and at once; versions compare with their beta number, and nothing is ever downgraded. Relays
  have no betas. The site is built from `master`, so a change to `tools/pages` counts only once it is there.
- **The feed's URL is a build constant, never a network value.** On Windows the app runs the installer the feed names,
  so a network-set URL, trusted by TLS alone, would let whoever controls a network's file run code on every Windows
  member. Linux and relays would not be affected (their repositories and GPG keys are installed by the user), and
  elsewhere the feed only drives a notice. A network that ships its own builds changes the constant in its own build.
  Mirrors, if ever needed, come with release signatures checked against a key in the build and a refusal of any
  version older than the running one; not built until a mirror is needed.
- The core checks it through the same Tor fetcher every `updateCheckInterval`, and exposes
  `OrchestratorRuntime.updates: StateFlow<AvailableUpdate?>` (a version newer than the running one, with this
  platform's asset). What to do with it is the GUI's, per platform. `checkForUpdates()` reads the feed at once, for
  *Check for updates* in Settings → Advanced, below the running version; what it finds is shown there too, also if its notice was dismissed.
- The running version is a build constant (`-PappVersion`, as the release workflows pass it today).

### 4.2 Linux desktop: a dnf repository

- CI signs the jpackage RPM (`rpmsign`, a GPG key in a GitHub secret). That full RPM is the GitHub release's, for
  whoever installs by hand. The Pages workflow makes the repository from it: the desktop packages below, signed
  metadata (the relay's packages stay release assets, named with `createrepo_c --baseurl`), and a `yapyap.repo` with
  `gpgcheck=1`, `repo_gpgcheck=1` and the key's URL.
- **The repository splits the desktop RPM** (`tools/pages/split-rpm.sh`), so that an update downloads what changed and
  not all 90 MB. Delta RPMs are no way to do it: Fedora dropped them in Fedora 40 and its dnf5 cannot apply them.

  | Package          | Holds                                              | Size  | Changes with                   |
    |------------------|----------------------------------------------------|-------|--------------------------------|
  | `yapyap`         | our own modules, the launcher and its options      | 11 MB | every release                  |
  | `yapyap-libs`    | the smaller libraries, which ProGuard cuts to what we use | 16 MB | some releases           |
  | `yapyap-runtime` | the Java runtime, Skiko, WebRTC, Tor and other large libraries | 63 MB | an upgrade of one of them |

    - A package whose content is the live site's keeps its version and its very file; jars count without their entries'
      timestamps, which every build changes. `yapyap` requires the exact versions it was built with.
    - jpackage's launcher asks `rpm` for the files of its own package and starts only if `libapplauncher.so` and the
      `lib/app` and `lib/runtime` folders are among them, so `yapyap` owns those too.
    - That launcher also passes itself its class path through a pipe and reads it only once. A user with very many pipes
      open gets pipes of 8 KB, and a class path of 145 jars, cut off, crashed the app before Java started. So the image's
      class path is one `classpath.jar` whose manifest names the others (`composeApp/build.gradle.kts`); it changes with
      them, so `yapyap` holds it.
    - `rpm/packages.json` on the site says what the live packages hold. If it cannot be read, the site build fails and
      the old site stays: starting over would make everyone download everything. Only a 404 starts a new repository.
    - The release before the newest stays in the repository, because dnf goes by metadata up to 6 hours old. A withdrawn
      release goes.
    - The full RPM obsoletes `yapyap-libs` and `yapyap-runtime`, so it installs over the split packages, and the next
      update from the repository splits it again (one full download).
    - A new large library is added to the rules in `split-content.py`; without that it lands in `yapyap-libs`.
- A user adds it once, then `dnf upgrade` and Discover (through PackageKit) update YapYap:

  ```bash
  sudo dnf config-manager addrepo --from-repofile=https://<owner>.github.io/YapYap/yapyap.repo
  ```
- **Betas** are in a second repository, `rpm-beta/`, which `yapyap.repo` names as `yapyap-beta`, switched off. It adds to
  the first one: a package whose content that one has stays there, and it is empty while no beta is newer than the
  release. dnf takes the newest of both, so the release replaces its betas.
- **From inside the app** (`LinuxPackageUpdates`). The RPM ships `/usr/libexec/yapyap-updates`, which the app runs as root
  through `pkexec`; the system asks for the password in its own dialog, worded by the package's polkit policy. The helper
  takes only `repository` or `update` and `stable` or `beta`; the addresses and the commands are its own, and dnf
  checks the signatures. Each call writes `yapyap.repo` anew, so a file from before the betas gets them too.
    - **Update now** on the notice sets the repository up and updates in one go, then the notice offers the restart.
    - Settings → Advanced has *Update YapYap with the system* while the repository is not set up, and the beta switch
      changes the repository once it is; without the password neither changes.
    - Without polkit or dnf, and on image-based Fedora, the notice stays as it was: the system's updates install it.
    - A `.deb` of the desktop app would ship the same helper with apt's steps; the app would not change. PackageKit was
      the other way: it covers both, but cannot add a repository and is not on every system (2026-12-30).
- Requirements: the RPM version always rises (the tag's version already does); AppStream metadata only if YapYap should
  also show up when browsing Discover.
- **Restart prompt:** RPM swaps files by rename, so the running JVM keeps its old files. The GUI compares the
  version in the image's launcher configuration with the running one (on focus and every few minutes) and offers "Restart to update", which starts `jpackage.app-path` and exits. The feed (§4.1) is not needed for this; it
  only covers a machine that has not run `dnf` yet ("a new version is out").
- Links and files open with `xdg-open` (the RPM requires `xdg-utils`), not through AWT, whose Linux support needs GTK.
- A `.deb` desktop package and an apt entry can come later from the same pipeline; Fedora goes first.

### 4.3 Windows: the MSI from inside the app

- `upgradeUuid` fixed in `composeApp/build.gradle.kts` (unset today, so every MSI would install beside the last) and a
  per-user install, so no admin prompt. Changing the install scope needs one manual reinstall by existing users.
- On an update the GUI downloads the MSI, checks its SHA-256 against `release.json`, runs `msiexec /i <msi> /passive`
  detached, and exits. The installer is unsigned, so SmartScreen warns on each update.
- **Folders with letters of another language.** jpackage's launcher hands Java its paths in Windows' code page, so the app
  did not start from under a home like `C:\Users\Łukasz` on an English Windows. `packaging/windows/utf8-launcher.ps1`
  declares UTF-8 in the launcher's manifest, and the MSI and EXE are built from that app image. Tor, a program of its
  own, gets such a folder by its short name (`torDirectory`).
- The installer ends without starting the app, so it puts an icon on the desktop and a "YapYap" folder in the Start menu
  (jpackage names that folder after the vendor, "Unknown" until one was set). Opening the installer of the installed
  version again shows Windows' "Change, repair, or remove" screen: the app is installed. The `.exe` only unpacks and runs
  an MSI of the same product, so after the `.msi` it is refused as already installed.

- **Only its own files are removed.** jpackage's installer deletes the whole folder it installed into when it is removed,
  and an update removes the old version first: up to 0.4.3-beta4, whoever had chosen their desktop as the folder lost
  everything on it (reported 2026-12-30, seen again in a VM). `packaging/windows/installer/main.wxs`, jpackage's template
  with our changes, switches that off for the MSI and the EXE, and keeps the chosen folder in the registry, since the
  uninstaller otherwise looks for its files in the default one. A folder goes only once it is empty.
  `installer-check.ps1` fails the build if the deletion is back.
- **Updating from such a version.** The old version's own uninstaller does the deleting, so ours first deletes the registry
  key it reads the folder from. In a folder of the user's choice, the old YapYap files then stay behind. Uninstalling such
  a version by hand still deletes the folder.
- **An update goes to the default folder,** wherever the version before it was. The app updates itself only there.

### 4.4 Relays: packages and a timer

- `nfpm` builds a `.deb` and an `.rpm` per architecture (amd64, arm64) from the H6 jlink runtime, built natively on
  GitHub's arm64 runner: the runtime, the launcher, the systemd unit and a sysusers file for the service user. The
  key and data directories stay as in headless plan §6. A first install enables and starts the relay and the timer.
- The packages go into the same Pages repositories (an apt repository beside the dnf one, signed with the same key).
- The package ships `yapyap-relay-update.timer` (daily, randomized delay) that upgrades only YapYap
  (`apt-get install --only-upgrade yapyap-relay` or `dnf -y --refresh upgrade yapyap-relay`), independent of whether the host
  runs `unattended-upgrades` or `dnf-automatic`. The post-install script runs `systemctl try-restart yapyap-relay`.
- systemd stops the relay with SIGTERM: the launcher's shutdown hook stops the node and waits for it (up to 30 s).
- **Home Assistant:** after a plain release tag's image is pushed, `relay-image.yml` commits the add-on's new `version`
  and image tag to `master`; HA's Supervisor then offers the update or installs it itself. `repository.yaml` in the root
  makes the repository one HA can add. A run by hand pushes the image as `dev`.
- The container image stays for HA and anyone who wants one.

### 4.5 macOS and Android

- **macOS:** Intel only for now (GitHub's arm64 runners are rarely available, 2026-12-22); a notice with a link to the dmg; every update needs the same Gatekeeper bypass as the first install,
  and one Keychain prompt (guide §7).
  Replacing the app bundle in place (a download made by our own client may not be quarantined) can be tried later.
- **Android** (`SelfUpdater`, owner decision 2026-12-31): the APKs of a GitHub release, `play` and `foss` alike, install
  their own updates. Which Google services an APK carries and who updates it are two questions; the flavor answers only
  the first.
    - The feed names an APK per flavor and processor (`android-foss-arm64-v8a`), and an app takes its own, so `foss` never
      turns into `play`. `android` is the universal `play` APK, for versions up to 0.4.4-beta1, which only link to the release page. An APK
      that a release lacks keeps the whole release out of the feed.
    - "Update now" downloads the APK straight into a session of Android's installer, checks its SHA-256 and commits it.
      Android itself refuses one that is not signed with the installed app's key.
    - The first time, the app opens the system's page where the user allows it to install apps. After that Android installs
      without a question (`UPDATE_PACKAGES_WITHOUT_USER_ACTION`; seen on Android 12 and 16, 2026-12-31). It still asks when
      the app tries again within about half a minute, and some phones may always ask: then its question comes up in the app.
      Android 12 gives no answer when the user taps beside that question, so the offer comes back after 10 seconds.
    - Android ends the app to replace it and does not open it again. `BootReceiver` brings the node back in the always-on
      mode, and a notification opens the new version.
    - A new version's notification opens the app, whose notice installs it.
    - **A store's build** (`-PupdateCheck=false`) does not look for releases, and has neither the installer's code nor its
      permission: both are in `androidApp/src/selfUpdate`, which only the release APKs built without that option compile.
      Google Play forbids `REQUEST_INSTALL_PACKAGES` for self-updates. `:androidApp:checkInstallPermission` checks the
      manifest of either kind. A debug build has another package id, so it only links to the release page.
    - A store signs with a key of its own unless it is given ours (F-Droid: a reproducible build), and Android installs no
      update signed with another. Moving between a store and GitHub then means uninstalling, which deletes the data.

## 5. Open for the owner

- Bounds for each N field: the configs' own checks and the invariants for now (owner, 2026-12-22; the loop periods
  were made so that even a huge value cannot stop a loop for good).
- The policy fetch cadence (`NetworkPolicyConfig`: 6 h refresh, 15 min retry, 2 min timeout, 64 KiB), placeholders.
- The relay pledge default (headless plan §7, still open).
- The GPG signing key: generate it, keep a copy offline, store it as the secret `PACKAGE_SIGNING_KEY`. A lost or
  replaced key means every Linux user has to import the new one by hand.
- GitHub Pages is on (2026-12-22, `https://kswiorek.github.io/YapYap/`): that address is baked into every install, so
  neither the account nor the repository can be renamed.
- The release feed cadence (`ReleaseFeedConfig`: 6 h, 15 min, 2 min, 64 KiB), placeholders.

## 6. Phases

Each phase is its own commit with tests per the testing standards; docs in the same change.

- [x] **U1 — Config audit applied.** §3 classes: the new N fields registered (with a list field type for
  `iceServers`), a user's value of a network field while no policy sets it, `singleDevicePerCall` in, the C fields moved into
  code, per-field bounds, the new two-device invariants; every N field read live. Delete
  `docs/update config diagram.mmd`. Tests: bounds
  refuse,
  invariants refuse a policy that breaks them, non-network ids ignored, a policy value beats the user's, a user value
  applies to a network field the policy leaves out.
  *As built:*
    - **Precedence:** `ConfigStore` layers defaults, the user's values and the network's, in that order. `updateUser`
      takes user fields only. `Setting.setByNetwork` marks a value the policy set, and the
      GUI adds "Set by your network." to its description. `userSettings.toml` holds the user's values of both kinds;
      `state.toml` is now the network cache only (it was a dump of the whole effective config, read back only to
      project the network fields; an old one reads as empty).
    - **Registry:** 54 network fields and 9 user ones. Fractions (`relayTargetSuccessProbability`, `minRelayScore`,
      `linkKeeperRetryJitter`) are whole percents in the settings. The fallback STUN list is a text field of urls, one
      server each, without credentials (TURN with credentials comes from devices' offered servers). Groups are single
      words (`Lifetimes`, `Delivery`, `Relays`, `Availability`, `Links`, `Sessions`, `Sync`, `Presence`, `Files`),
      because they are the TOML tables of the files a relay owner edits by hand. `ackLifetime` and `gracePeriod` kept
      their ids but moved group, so a value set under the old group is dropped once.
    - **Bounds:** a `NumberField` now enforces its own `min`/`max` (only the GUI checked them before). Apart from
      the positivity rules in each config's `init` and the invariants, no network field has bounds yet: the values are
      the owner's (§5).
    - **Constants:** `TOR_MAX_PAYLOAD_BYTES`, `TOR_ONION_PORT` and `WEBRTC_MAX_PAYLOAD_BYTES`. Both data channels use
      one `reliableChannel()`. `MessageLimits.FIXED`, `TRANSPORT_LIMITS` and `FILE_LIMITS` replace the derivation
      from config. (The limit `StateFlow`s in `ConfigStore` stayed until U9.)
    - **Live reads:** an audit of every network field found each one read at its use. The ICE servers apply to new
      connections, and a sleep already running ends on the old value.
    - **Dead field:** `syncOfflineRetryDelay` was never read and is deleted.
    - **New invariant:** `sweepInterval > pingInterval`.

- [x] **U2 — Policy fetch.** `Platform.httpFetcher` over Tor's SOCKS port, the loader, the `state.toml` cache, the
  `networkPolicyUrl` setting, the status on the config service. Tests: accepted, rejected whole (bounds, invariants,
  unknown schema),
  unknown keys ignored, fetch failure keeps the policy, cache used at start, `networkPolicyUrl` replaces the
  chain's URL.
  *As built:* `NetworkPolicyLoader` (wiring) fetches once Tor reports `Ready`, every `refreshInterval` (6 h) after a
  file lands, `retryDelay` (15 min) after a try that lands nothing, and at once when the url changes; one fetch has
  `fetchTimeout` (2 min) and reads at most `maxBytes` (64 KiB). These four are `NetworkPolicyConfig`, internal and
  not settings; the values are placeholders for the owner. Until U3 the url is `networkPolicyUrl` (group `Network`)
  or `DEFAULT_NETWORK_POLICY_URL`, the raw file on `master` until U4 moved it to Pages; the repository root holds a
  `network.toml` that sets nothing. `ConfigStore.applyNetwork` checks a policy alone on the defaults (bounds and
  invariants), so the user's own values can never make the network's file rejected; the user's values then apply
  onto it, and one that clashes is dropped and logged like any invalid override. The status
  (`NetworkPolicyStatus`: url, last acceptance this start, `NetworkPolicyProblem`) is `runtime.config.networkPolicy`;
  the GUI shows it with the admin field in U3. `TorBackend.socksPort()` reads Tor's listener per fetch.
- [x] **U3 — Policy source on the chain.** `SetNetworkPolicySource`, the fold rule (admins only, last wins, empty
  resets), `network_policy_source` and its migration, the admin GUI field. Tests: the fold's negative paths (non-admin,
  sealed, backdated), codec round trip.
  *As built:* event kind 12 (9 and 10 stay reserved for the mobile branch's push kinds). No `network_policy_source`
  table or migration: the fold re-runs from the chain at every start, so the projector's `networkPolicySource` flow
  carries it (`Unfolded` before the first fold, `Default`, `Url`). `AdminService.networkPolicyUrl` and
  `setNetworkPolicyUrl` (refused `InvalidPolicyUrl` unless empty or https); Settings → Advanced has a Network policy
  section with the status for everyone and the field for admins. The dynamics fuzzer emits the event from any device
  and checks that the network's source is a VERIFIED, well-formed one.
- [x] **U4 — Release feed and notices.** `release.json` in the release workflows, the feed port, `runtime.updates`,
  notices on every platform, the Linux restart prompt.
  *As built:*
    - **The site:** `.github/workflows/pages.yml` builds it whole on master (`tools/pages/build-site.sh`) when
      `network.toml` changes and after each release workflow. Its deploy is a job of its own: "Re-run failed jobs"
      deploys the site already uploaded, while re-running all of it uploads a second one, which is refused. Started by hand
      with a `runner`, it runs on a runner of one's own with that label, for when GitHub gives none: a just-in-time one in
      a throwaway container for each of the two jobs, since the repository is public. `release-feed.jq` publishes the newest release only once
      every expected file is uploaded, so a release whose Windows build failed is offered to nobody until that is
      rerun. A tag with a suffix (`v1.2.3-beta4`) is never offered.
    - **Core:** `ReleaseFeedLoader` (wiring) reads `RELEASE_FEED_URL` through the policy's Tor fetcher (now
      `TorFetcher`) with `ReleaseFeedConfig` (6 h, 15 min, 2 min, 64 KiB: placeholders) and exposes
      `OrchestratorRuntime.updates`, without a port of its own (like the policy's status). A relay does not read it.
      The version is `BuildInfo.VERSION`, generated from `-PappVersion`; `-PupdateCheck=false` builds without the
      check (F-Droid).
    - **GUI:** `UpdateController` and `UpdateBanner` in the shell, the platform's `AppUpdater` in `YapSession`. The
      RPM install points to the system's updates, macOS to the dmg, a portable image to the release page;
      Android also posts one notification per version. A development run says nothing. Dismissing lasts until the next
      start.
    - **Restart prompt:** the version on disk is the `yapyap.version` option in the image's `lib/app/YapYap.cfg`, so
      the build writes no file of its own. The restart drops `_JPACKAGE_LAUNCHER` from the environment: a launcher that
      inherits it starts a bare `java`.
- [ ] **U5 — dnf repository.** RPM signing, `createrepo_c`, Pages, `yapyap.repo`; check an upgrade with `dnf` and
  Discover on Fedora.
  *As built (open: the key, and an upgrade of the desktop app through Discover):* `tools/pages/sign-rpms.sh` signs in
  the release workflows and `build-site.sh` writes `rpm/`, `yapyap.repo` and `yapyap.asc`. The repository lists the
  newest complete release and the desktop app's one before it. The secret is `PACKAGE_SIGNING_KEY`, an ASCII-armored
  private key without a passphrase;
  without it, or for a release built before it was set, the site carries the policy and the feed but no repositories.
  Checked in containers with a throwaway key and stand-in releases: signed metadata and packages verify, unsigned ones
  are refused, `dnf` installs and upgrades (Fedora 45). The split packages (2026-12-23) were checked the same way, with
  stand-in releases made from 0.3.6 and 0.4.0: from the full 0.4.0 to the split packages (86 MB), then 25 MB with
  changed
  libraries and 11 MB without, a full RPM over the split ones and back, and removal.
- [ ] **U6 — Windows updater.** `upgradeUuid`, per-user install, download, hash check, `msiexec`.
  *As built (open: never run on Windows):* `DesktopUpdater` downloads the MSI directly, not over Tor (as `dnf` and a
  browser do), checks its SHA-256, stops the node and starts a script that waits for the app to be gone, runs
  `msiexec /passive` and then the app again with its arguments, and deletes the download. Only an install under `%LOCALAPPDATA%\YapYap` updates itself; a portable copy and an older machine-wide install
  are sent to the release page. The MSI also gets a Start menu entry, since its folder is hidden from users.
- [ ] **U7 — Relay packages.** nfpm `.deb`/`.rpm` for amd64 and arm64, the apt repository, the update timer, restart
  on upgrade, the HA version bump in CI. Check on a Debian arm64 host: install, upgrade by the timer, restart.
  *As built (open: arm64, and the first HA version bump):* `headless/packaging/linux` and
  `relay-packages.yml`. The package holds the relay, a Corretto 21 jlink runtime and only its own processor's Tor and
  SQLite libraries (67 MB). A first install enables and starts the relay and the timer; an upgrade restarts a running
  relay; removal keeps the data and the keys. apt cannot name a package on another host, so the `.deb` files are on
  Pages. Checked in x86_64 systemd containers (Debian 12, Fedora 45) with real Tor: install from the signed
  repository, invite and status, upgrade by the update unit, clean stop in about a second and restart.

- [x] **U8 — Byte and duration inputs.** The settings get typed values the GUI renders as a size input (number and
  unit, KB to GB) and a duration input (number and unit, seconds to days), instead of raw bytes and `Duration`
  strings.
  *As built:* `NumberSetting.unit` is a `NumberUnit` (`BYTES`, `PERCENT`) instead of a string; `PeriodSetting` already
  carried a `Duration`. Both render as a whole number with unit chips under it (B to GB, ms to days), opening in the
  largest unit that shows the value exactly. Picking a unit keeps the number. The files keep raw bytes and `Duration`
  strings, and an endless duration (`Infinity`) can be written only there.
- [x] **U9 — Fixed limits as plain values** (last, with the cleanup). Since U1 the size limits are constants, but
  `ConfigStore` still published them as `StateFlow`s; their consumers, and `OrchestratorRuntime`'s, take plain values.
  *As built:* `NodeGraph` hands out `MessageLimits.FIXED`, `TRANSPORT_LIMITS` and `FILE_LIMITS`; `ConfigStore` holds
  only values that can change.

## 7. Docs to update with the implementation

- `docs/guide.md`: §2 (the policy loader), §5 (`torFetcher`), §8 (status).
- `docs/modules/global events.md` (`SetNetworkPolicySource`), `docs/modules/gui-api.md` (`runtime.updates`, the policy status),
  `docs/modules/headless/plan.md` (packages replace the container on boards; H6's Containerfile stays for HA).
- `.maister/docs/standards/architecture/config-and-limits.md` (network values come from the policy file; their bounds),
  `.maister/docs/project/{architecture,tech-stack,roadmap}.md`.
