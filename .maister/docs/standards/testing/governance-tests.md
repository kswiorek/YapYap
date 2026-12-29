## Governance Tests

Executable tests that gate the build beyond unit behavior. Two governance standards live elsewhere with their full
detail: layer dependency and data-ownership enforcement by ArchitectureTest (see architecture/dependencies.md), and the
GUI import allow-list contract (see frontend/gui-boundary.md). This file covers the remaining project-specific testing
rules, deriving from docs/guide.md §9, docs/modules/e2ee.md (Test coverage), docs/modules/room events.md and docs/modules/transport.md.

### New wire types need codec round-trip tests

A new envelope or payload type gets a codec with round-trip tests, plus an observability profile if it adds routing
metadata. This is step 5 of the writing-new-code checklist and step 1 of the envelope-redesign implementation order. In
practice: 22 commonTest files assert encode/decode round-trips plus reject-bad-input cases (e.g.
`MessageEnvelopeCodecTest`: `messagePayload_text_encodeDecode_roundTrip`, `decode_rejectsTruncatedBuffer`).

Source: guide.md §9.

### Negative-test discipline for verification and visibility

Verdict expectations follow the authenticity-only discipline: ignored events are stored VERIFIED (authentic, no effect);
only proven forgeries are REJECTED. Each serving/rendering path gets its own negative test (done-criteria d3):
out-of-closure content is never returned by any render path — page, preview, live window insert, notification event —
each path its own test; never-members are never rendered as normal; bounded serve never leaks past the removal closure;
non-admin ops are published-and-ignored (stored VERIFIED, no shadow effect).

Source: global events.md §9.

### E2EE required-test matrix (tamper, reorder, race, key lifecycle)

The E2EE layer's documented test coverage is normative (the unit and integration tables in docs/modules/e2ee.md): X3DH
3-DH/4-DH agreement and SPK/OPK id mismatch rejection; ratchet round-trip, out-of-order, snapshot restore, header/body
tamper rejection; session-manager bootstrap, `FOUR_DH` rejection without a reserved OPK, simultaneous init, handshake
re-attach, generation reset, idle supersede, superseded late decrypt and per-generation retention prune; crypto
maintenance forgetting banned peers; the SQL session store (canonical invariant, `latestGeneration`, `deletePeer`); AEAD
and AAD tamper rejection. Key-lifecycle changes (SPK rotation, OPK reservation) extend this matrix in the same change.
Specific named tests are cited in the doc for each hardening behavior (e.g. `decrypt_rejectsTampered*`,
`simultaneousInit_bothDecryptAndContinue`, `idleSupersede_newGenerationHandshakeRoundTrip`).

Source: e2ee.md — Test coverage.

### Paired fold fuzzers re-run on any seal fix; extractions proven unchanged

The two seal-algebra implementations (global and room folds) are kept honest by paired dynamics fuzzers: a seal fix
lands in both folds and both fuzzers re-run. The room fuzzer needs no crypto stub (the fold reads the verdict column —
synthetic rows suffice). Any extraction of shared fold machinery is its own mechanical commit proven by the global
dynamics fuzzer (20k seeds) plus projector tests run unchanged.

Source: room events.md §4, §8.

### Live integration tests are opt-in; WebRTC natives can be flaky

Integration tests (live loopback Tor, local two-peer WebRTC, live Tor + WebRTC, real OS keyring, live router/file flows)
are excluded from the default jvmTest run and execute only with `-PintegrationTests=true`. Tests of this kind must be
named `*IntegrationTest` and added to the default-off exclusion list in core/build.gradle.kts so they never run in
normal builds or CI. Some live/native WebRTC tests can be flaky with thread-attach warnings from the native WebRTC
library — treat
flakes accordingly. Existing router tests (`DefaultRouterContractTest`, `DefaultRouterOutboxTest`,
`DefaultRouterE2eeIntegrationTest`) remain the safety net for router refactors; add focused unit tests for extracted
classes where practical (recording transports, a fake dispatcher).

A fault that needs several devices, closing and restarting them, or a relay belongs in the sandbox (`:testnet`,
docs/modules/testnet.md), which is opt-in with `-Ptestnet=true`. CI runs only its call scenarios, every night.

```shell
./gradlew :core:jvmTest -PintegrationTests=true --rerun-tasks
# New live-backend test: name it FooIntegrationTest and add
# excludeTestsMatching("*FooIntegrationTest") to the default-off list
```

Source: transport.md.
