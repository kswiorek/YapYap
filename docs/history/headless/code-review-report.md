# Code Review Report

> **Resolved (2026-12-22):** C1, W1-W6 and the informational points are fixed on this branch. Info 11 covers the
> third-party actions only; GitHub's own stay on their major tags. Info 3 is a limit on the body, not on slow headers.

**Date**: 2026-12-22
**Path**: branch `headless` against `master` (`git diff master...headless`, head 83b3d38b)
**Scope**: all, weighted to correctness bugs and security
**Status**: Critical issue found

## Summary

- **Critical**: 1
- **Warnings**: 6
- **Info**: 12

Recommendation: do not merge before C1 is fixed; fix W1 to W3 before the first relay release. See the end.

"Verified" below says how: *run* (a small local program against the same JDK or library, no network), *traced* (read
through the code), or *unverified*.

## Critical Issues

### C1. Every new script is committed without its executable bit, so the release workflows fail and the relay package cannot start

- **Location**: `.github/workflows/desktop-release.yml:130`, `.github/workflows/relay-packages.yml:71` and `:76`,
  `.github/workflows/pages.yml:47`; files `tools/pages/build-site.sh`, `tools/pages/sign-rpms.sh`,
  `headless/packaging/linux/build-packages.sh`, `headless/packaging/linux/update`, `headless/packaging/linux/yapyap-relay`
- **Category**: release. Fixable: yes.
- **Scenario**: `git ls-tree -r headless` shows mode `100644` for all of them; the repository has `core.fileMode=false`,
  so git does not track the bit locally. The workflows run the scripts by path:
  - Pages: merging changes `network.toml` and `tools/pages/**` on master, so the first run starts at once and ends with
    "Permission denied" (126). No `network.toml` is published and every device's policy fetch fails.
  - Desktop release: the Linux job fails at "Sign the RPM", and `release` needs every build job, so no desktop release
    is published for any system.
  - Relay packages: fails at "Build the packages".
  - Once only the workflow calls are fixed, the packages are still broken: `build-packages.sh` copies `update` and
    `yapyap-relay` as they are and `nfpm.yaml:16-19` sets no mode, so nfpm takes the source file's. `/usr/bin/yapyap-relay`
    and `/opt/yapyap-relay/update` install as 0644, and `ExecStart` of both units fails with 203/EXEC.
- **Verified**: modes and `core.fileMode` read from git; running a 0644 script by path gives 126 (run). nfpm taking the
  source mode is from knowledge of nfpm, not run.
- **Fix**: `git update-index --chmod=+x` on the five files. Also set the modes in `nfpm.yaml`
  (`file_info: { mode: 0755 }` on `update` and `yapyap-relay`), so the package does not depend on the checkout.

## Warnings

### W1. `yapyap-relay reset --yes` always fails on a running relay

- **Location**: `headless/src/main/kotlin/org/yapyap/headless/RelayNode.kt:84-89`
- **Scenario**: `resetLocked()` calls `orchestrator.resetApp()` directly. `DefaultOrchestrator.resetApp()`
  (`DefaultOrchestrator.kt:211-217`) throws unless the state is ResetRequired, Stopped, Failed or SetupRequired. A set-up
  relay, and one waiting with its invite, is `Running`. The operator gets
  "error: resetApp() requires ...", nothing is reset, and `invite` was already set to null, so `yapyap-relay invite`
  then says "No onboarding is pending" while the onboarding still is. The GUI does stop first (`YapSession.kt:177-179`).
  `RelayNodeTest.handle_reset_...` passes because its fake `resetApp()` has no precondition.
- **Verified**: traced.
- **Fix**: call `orchestrator.stop()` before `resetApp()` (it is a no-op unless Running), clear `invite` after the reset
  succeeded, and give the fake the real precondition.

### W2. `systemctl stop` or a package update cuts the relay's shutdown short and marks the unit failed

- **Location**: `headless/packaging/linux/yapyap-relay.service:17`; `headless/src/main/kotlin/org/yapyap/headless/Main.kt:64`;
  `core/src/commonMain/kotlin/org/yapyap/orchestrator/DefaultOrchestrator.kt:168-169`
- **Scenario**: `ExecStop` runs `yapyap-relay stop`, which returns as soon as the node answers "Stopping.", before it has
  stopped. systemd then sends SIGTERM to what is left. The shutdown hook calls `orchestrator.stop()`, which returns at
  once because the state is already `Stopping`; the hook ends and the JVM halts in the middle of `node.stop()`. The JVM
  exits with 143, which systemd does not count as success, so the unit shows as failed. This can happen on every stop and
  on the restart in every package update, whenever the node takes longer to stop than the client takes to exit. The
  database should survive a cut (WAL); what is lost is the orderly stop of the router and Tor.
- **Verified**: traced; `man systemd.service` requires ExecStop to be synchronous and lists SIGTERM the signal, not
  status 143, as clean. Not run under systemd.
- **Fix**: remove `ExecStop` (a plain SIGTERM runs the hook's stop to its end) and add `SuccessExitStatus=143`. Correct
  the sentence in `docs/modules/updates.md` §4.4. If the verb stays in the unit, it must wait for the process to end.

### W3. One offered TURN or STUN server that libwebrtc refuses breaks WebRTC for the whole network

- **Location**: `core/src/commonMain/kotlin/org/yapyap/transport/webrtc/backend/DefaultWebRtcBackend.kt:1051-1064`;
  `core/src/commonMain/kotlin/org/yapyap/protocol/envelopes/DeviceServices.kt:31-37`
- **Scenario**: offered servers from every device are added to each new session's ICE list, and only the url's scheme and
  length are checked. libwebrtc refuses the whole connection when one server is bad. With webrtc-java 1.0.2 (run):
  - `turn:host:3478` without a username or credential: `INVALID_PARAMETER ... TURN server with empty username or password`
  - `stun:`, `stun:host:99999`, `stun:not a host`: `SYNTAX_ERROR`

  So one member's typo makes `createPeerConnection` throw on every desktop for every new session: no calls and no direct
  links until that device publishes a correction. Ordinary use hits it too: the GUI saves url, username and credential as
  three settings, and saving the TURN url first publishes it without credentials.
- **Verified**: the refusals by running the desktop library; the path to them traced. Android's library is the same
  native code but was not run.
- **Fix**: a bad offer must never cost the session. Filter the offered servers where they are read, and if creating the
  connection fails, create it again with the configured servers only. In `OrchestratorConfig.offeredServices`, refuse a
  `turn:`/`turns:` url without both username and credential, and check host and port.

### W4. A policy url with an invalid port kills the policy loader until restart

- **Location**: `core/src/jvmCommonMain/kotlin/org/yapyap/wiring/TorFetcher.jvmCommon.kt:45`;
  `core/src/commonMain/kotlin/org/yapyap/wiring/NetworkPolicyLoader.kt:54`
- **Scenario**: an admin saves `https://example.org:80800/network.toml`. The admin service, the fold and
  `NetworkPolicyConfig` check only the `https://` prefix (and the length). `HttpURLConnection` throws
  `RuntimeException: IllegalArgumentException: port out of range`, which `catch (e: IOException)` does not take. It leaves
  `fetchOnce` and ends the loader's coroutine on every device that follows the chain's url. When the admin corrects the
  url, running devices never fetch it: only a restart helps, against the rule that a policy can never stop its own
  replacement. The scope has no exception handler, so on Android an uncaught exception would end the process; whether
  Android's own `HttpURLConnection` throws the same type is unverified.
- **Verified**: the exception by running JDK 21 and 25; the rest traced.
- **Fix**: in the fetcher, turn every exception but `CancellationException` into `TorFetch.Failed`.

### W5. A control client that leaves before its reply takes the relay down

- **Location**: `headless/src/main/kotlin/org/yapyap/headless/ControlSocket.kt:47-57`
- **Scenario**: only `accept()` and `handle()` are guarded. Ctrl+C on a slow verb (`reset --yes` once W1 is fixed), or a
  dropped ssh session, closes the client; writing the reply throws `IOException: Broken pipe`, which leaves `serve`,
  fails `runBlocking` in `Main.kt` and ends the relay without a clean stop (systemd restarts it, a bare container may
  not). Likewise a client that connects and sends nothing blocks `readLine()` for good, so no other verb, `stop`
  included, is answered. The socket is owner-only, so this is robustness, not security.
- **Verified**: broken pipe by running; the rest traced.
- **Fix**: catch `IOException` around the whole exchange with one client, and give the read a time limit that closes the
  client.

### W6. The publisher of device services cancels its own broadcast

- **Location**: `core/src/commonMain/kotlin/org/yapyap/orchestrator/runtime/identity/DeviceServicesPublisher.kt:32-36`
- **Scenario**: `collectLatest` also listens to `projector.stateChanges`. `publishSetDeviceServices` appends, folds and
  emits `DeviceServicesChanged` (`GlobalEventProjector.kt:879`), then broadcasts (`:473`). The emission makes
  `collectLatest` cancel the block that is still publishing, so the broadcast is dropped at its next suspension. The new
  block sees the committed list equal to the offered one and returns. Other devices learn of the server only by the later
  ping and sync. An unrelated identity change can also cancel a publish between the append and the fold.
- **Verified**: traced, not run. No existing test was found that covers the real projector with this publisher.
- **Fix**: `conflate().collect { ... }` in place of `collectLatest`, reading the current setting in the block.

## Informational

1. `core/src/commonMain/kotlin/org/yapyap/wiring/Settings.kt:161,225`: `fastRetryBudget` and `maxRelays` lack the
   `Int.MAX_VALUE` maximum the other Int fields have; `4294967297` is accepted and becomes 1. Add `max`.
2. `core/src/jvmCommonMain/kotlin/org/yapyap/wiring/TorFetcher.jvmCommon.kt:24-28`: no User-Agent is set. Android's
   default names the phone model and build, sent to the policy's host on each fetch (the default is from knowledge, not
   run). Set a fixed one.
3. `core/src/jvmCommonMain/kotlin/org/yapyap/wiring/TorFetcher.jvmCommon.kt:27`: the timeout applies to each read, not to
   the whole fetch as `NetworkPolicyConfig.fetchTimeout` says; a slow server can hold the loader far longer.
4. `composeApp/src/jvmMain/kotlin/org/yapyap/gui/session/DesktopUpdater.kt:47-54`: after a Windows update the app starts
   without this run's arguments (`--data-dir` is lost), though `restart()` keeps them; and the MSI stays in the temp
   directory after each update.
5. `composeApp/src/jvmMain/kotlin/org/yapyap/gui/session/DesktopUpdater.kt:77`: the script waits a fixed three seconds;
   its comment says it waits for the process to be gone.
6. `composeApp/src/jvmMain/kotlin/org/yapyap/main.kt`, `closeThen`: the new process starts before this one exits and
   releases the data directory's lock. The new JVM's start-up time should cover it; a slow exit would show "data
   directory in use" (unverified).
7. `.github/workflows/relay-image.yml:61`: a manual run from any branch pushes `:<appVersion>`, today `0.2.2`, the tag the
   Home Assistant add-on is built on. Push manual runs under another tag (the commit, for example).
8. `headless/packaging/home-assistant/`: there is no `repository.yaml` in the repository's root, which Home Assistant
   needs to add a repository, so the version commit reaches nobody yet (from knowledge; the plan calls the details open).
9. `headless/src/main/kotlin/org/yapyap/headless/RelayNode.kt:84-89`: a start that fails after a reset leaves the process
   alive in `Failed`, so systemd does not restart it; `Main.kt` checks for that only at the first start.
10. `.github/workflows/desktop.yml:40-42`: CI does not run `:headless:test`.
11. `softprops/action-gh-release@v2` and the other actions are pinned to a moving tag, some in jobs that hold
    `contents: write`. Pin the third-party ones to a commit.
12. `core/src/commonMain/kotlin/org/yapyap/wiring/ConfigStore.kt:198`: settings are written in place, not to a temporary
    file and renamed, so a power cut on a board can empty `userSettings.toml`; an unreadable file counts as no settings
    at start.

## Checked and found sound

- Release file names agree between Gradle, nfpm, `release-feed.jq` and `build-site.sh` (by reading). The feed filter was
  run on a list with a beta and an incomplete release, and on an empty list: both give null, which the script handles.
- Workflow expressions put no untrusted text into shell code; secrets reach only the steps that use them, by environment.
- Tor fetches hand the host name to the proxy unresolved (run on JDK 21 and 25), TLS uses the default validation, bodies
  are limited.
- The MSI is run only after its SHA-256 matched; paths reach the script through the environment.
- `SetDeviceServices` and `SetNetworkPolicySource`: trust rules, seals, decode bounds, commit, tombstones; migration 8
  matches the schema.
- Relay copies are evicted and stored in one transaction and leave the node's own rows alone.
- Relay devices: audience filters, frontier and serve gate, refusal of room content they author.
- `ConfigStore`: network over user, a policy applied whole or not at all.
- Size and duration inputs: overflow guards hold.

## Metrics

- Longest new function: about 40 lines (the fetch in `TorFetcher.jvmCommon.kt`), also the deepest nesting
- Potential vulnerabilities: none found that an outsider can exploit; W3 lets a network member disable WebRTC for all
- N+1 query risks: none found

## Prioritized Recommendations

1. C1: set the executable bits (one command, one commit).
2. W1, W2: one stop before the reset, two lines in the unit.
3. W3: fall back to the configured ICE servers.
4. W4, W5, W6: small, local fixes.
5. Then test. Tag-triggered workflows run from a `-beta` tag on this branch, but `pages.yml` runs only from master, and
   the workflows new on this branch can be started by hand only once they are on master.

## Not covered

- No workflow, package build, systemd unit, MSI, or Home Assistant add-on was run; no test suite was run.
- `docs/` were read only where the code needed them; test files only where a finding depended on them.
- iOS sources, `StateFlow` to plain-value changes beyond the diff hunks read, and the end of the routing diff (small
  call-site changes) were not read in full.
- The concurrent creation of one GitHub release by three workflows depends on the action's own retry (unverified).
