# E2EE key lifecycle — implementation plan

Implements the [key lifecycle design](../../modules/e2ee.md#key-lifecycle-design-2026-12-01) in `e2ee.md`: forget banned
peers, collapse sessions to one lane per peer, rotate signed prekeys (SPKs) through the global chain, and reserve
one-time prekeys (OPKs) for the next session's 4-DH handshake.

Written 2026-12-01. Each phase is one change that builds, passes `check`, and updates its docs in the same change
(guide §9.7). Phases 3 and 4 both build on phase 2; they touch some of the same files (`SessionBootstrap`, the
manager), so run them one after the other, not in parallel.

Ground rules for every phase:

- Wire and schema changes are plain pre-fleet changes: no compatibility shims, one migration per phase (the next free
  `N.sqm` at the time), run with foreign keys off and checked with `foreign_key_check` (guide §4).
- New wire types get codec round-trip tests; verification paths get negative tests (governance standard).
- When a test double disagrees with the new behavior, fix the test, never bend production code to it.
- Exceptions cross into protection only through `ProtectionException.mapCryptoSessionException`.

---

## Phase 1 — Forget banned peers — ✅ Done (2026-12-01)

Small and independent; can land first.

**Changes**

- `crypto/identity/PeerKeys.kt` — `PeerKeyDirectory` gains a status read (e.g. `getDeviceStatus(deviceId)`),
  implemented by `DefaultIdentityStore`.
- `crypto/store/CryptoSessionStore` (+ `DefaultCryptoSessionStore`, `Crypto.sq`) — `deletePeer(peerDeviceId)`:
  deletes the peer's `crypto_sessions` rows (skipped keys cascade).
- `crypto/e2ee/maintenance/CryptoMaintenance.kt` — before per-peer maintenance, for each peer in
  `listPeerDeviceIds()` whose device is `BANNED`: `deletePeer`. (A session row cannot outlive its device row — the
  `peer_device_id` foreign key — and bans never delete device rows, so there is no "unknown peer" case.) Phase 4
  extends the same sweep to OPK reservations and stored offers.
- `NodeGraph` — pass the directory into `CryptoMaintenance`.

**Tests**

- `CryptoMaintenance`: sessions of a banned peer are deleted; an active peer's are untouched.
- `DefaultCryptoSessionStore.deletePeer` (JVM): the peer's sessions and skipped keys go, other peers' stay.

**Done when** banned peers' sessions disappear on the next maintenance tick.

---

## Phase 2 — One session lane per peer (remove the epoch-2 upgrade) — ✅ Done (2026-12-01)

No behavior change in production (the upgrade is already `NEVER`); this removes code and state before the two
features build on the session layer.

**Wire** (`crypto/e2ee/session/CryptoSessionTypes.kt`, `CryptoWireCodec.kt`)

- `SessionWireFrame`: drop `sessionEpoch`; bump `SESSION_WIRE_VERSION` to 2; fix the size comment/overhead.
- `X3dhWireInfo`: drop `sessionEpoch`; keep `mode` and `oneTimePreKeyId` (phase 4 uses them).
- Remove `InnerSessionControl` and `RatchetInnerPlaintext.WithControl` (inner plaintext is payload only); phase 4
  adds the control block back in its new shape.

**Schema** (`Crypto.sq`, next migration)

- `crypto_sessions`: drop `session_epoch` and `offered_opk_id`; unique index on
  `(peer_device_id, role, session_generation)`; canonical-uniqueness index per `peer_device_id`.
- `session_id` derivation (`DefaultCryptoSessionStore.sessionId`) drops the epoch.
- Migration: rebuild `crypto_sessions` and **delete all existing session rows** (and their skipped keys). Pre-fleet
  this costs one re-handshake per peer; in-flight ratchet frames from before the upgrade fail and the pull path
  re-delivers them.
- `one_time_prekeys`: **dropped** (as built — it was never populated, since the upgrade policy was `NEVER` in every
  build); phase 4 creates its new table fresh. The vault wipe no longer enumerates OPK slots.

**Code**

- Delete `crypto/e2ee/session/Epoch2Upgrade.kt`, `crypto/e2ee/policy/OpkOfferBinding.kt`, `SessionUpgradePolicy`,
  `SessionStatus.PENDING`, `CryptoSessionException.MissingOfferedOpk` / `OpkConsumeFailed` (re-added in phase 4 as
  `UnknownOneTimePreKey`).
- `SessionBootstrap`: drop `createEpoch2AsInitiator`, `bootstrapEpoch2Responder`, `loadPendingEpoch2Initiator`;
  the responder dispatches on `wire.mode` (only `THREE_DH` accepted until phase 4).
- `DefaultCryptoSessionManager`: drop epoch selection (`latestEncryptEpoch`), the epoch-2 promote/confirm calls and
  the OPK-offer attach; `CryptoSessionStore` loses `latestEncryptEpoch`, `markEpochSuperseded`,
  `clearOfferedOpkIds` and the `sessionEpoch` parameters.
- `SimultaneousInitPolicy`: drop epoch arguments.
- `CryptoSessionConfig`: drop `pendingEpoch2Retention` and `offeredOpkRetention`; `CryptoMaintenance` drops the
  pending-epoch-2 delete and the offer prune.
- Delete `OpkRepository` / `DefaultOpkRepository` / `OpkStatus` and their wiring, the `one_time_prekeys` column
  adapters, and the OPK listing in the vault wipe.
- `PeerKeys.resolvePeerPreKeyBundle` loses its SPK-pin parameter (it only served the epoch-2 pin).
- Kept for phase 4: the 4-DH primitives in `X3dhHandshake`, `LocalOneTimePreKey`, `KeySlot.OneTimePreKeyPrivate`
  (its keyring name is a stable contract).
- Remove the `upgradePolicy` constructor parameter from tests' `managerForPeer`.

**Tests**

- Delete the epoch-2 tests in `DefaultCryptoSessionManagerTest` (`epoch2_*`, `opkOfferBinding_*`,
  `housekeeping_prunesExpiredOfferedOpk*`) and `X3dhHandshakeTest`'s epoch-2-specific cases; keep the 4-DH agreement
  test in `X3dhHandshakeTest` (phase 4 uses it).
- Update `CryptoWireLimitsTest` and codec round trips for the new frame layout.
- Everything else (simultaneous init, handshake re-attach, generation reset, idle supersede, superseded late decrypt)
  must pass unchanged apart from the removed epoch arguments.

**Docs**: `e2ee.md` — replace the Epochs / Epoch-2 upgrade flow / dual-epoch backlog text with the one-lane model;
wire format summary; test tables.

**Done when** no `sessionEpoch` remains in `core/` and the session test suite is green.

---

## Phase 3 — SPK rotation — ✅ Done (2026-12-02)

As built, where it differs from the plan below: `SignedPreKeyStatus` and `StoredSignedPreKey` live in
`crypto/identity` (crypto's rotation reads the status; orchestrator owns the table and may import crypto);
`DefaultIdentityStore` takes a `clock` for the activation/retirement timestamps instead of callers passing
them; the SPK id derivation moved to `CryptoProvider.signedPreKeyIdFromPublicKey`; `LocalKeys` lost the unused
`getCurrentLocalSignedPreKey` and `resolveLocalSignedPreKey` became `findLocalSignedPreKey` (null = unknown →
`UnknownSignedPreKey`, a missing keyring half still throws `MissingKey` → `DEFER`); the publisher also skips a
banned local device, and republishes a PENDING key the fold never activated after one rotation period.

**Protocol** (`protocol/envelopes/GlobalEventPayload.kt`)

- `GlobalEventKind.SET_SIGNED_PRE_KEY(7)` and `GlobalEventPayload.SetSignedPreKey(publicKey: ByteArray,
  signature: ByteArray)` with encode/decode and `require` bounds (key length, signature length).
- Codec round trip in `GlobalEventPayloadCodecTest`.

**Fold** (`orchestrator/fold/global/GlobalFold.kt`)

- New branch: valid iff the author device exists, is `ACTIVE` at this position, is not sealed (same seal rule as
  other events by a revoked principal), and `crypto.verifyBinding(authorDevice.signingKey, publicKey, signature)`.
  Otherwise ignore (verdict as for an invalid add).
- `FoldDevice` carries the current SPK (from `AddDevice`, then each valid `SetSignedPreKey` in canonical order); the
  fold result exposes it.
- Re-run the paired global/room fold fuzzers; add the event to the fuzzer's generator.

**Projector** (`orchestrator/fold/global/GlobalEventProjector.kt`)

- Replace first-write-wins seeding with: for each committed device, if the fold's current SPK differs from the stored
  `ACTIVE` one, write it `ACTIVE` through `IdentityWriter`. For a peer, delete its previous SPK row. For the local
  device, mark the previous one `RETIRED` with `retired_at = now`, and promote our matching `PENDING` row (keeping its
  `created_at`; set `activated_at = now`).
- `publishSetSignedPreKey(spk)` beside `publishRemoveDevice`.

**Schema** (`Identity.sq`, next migration)

- `signed_prekeys`: replace `is_active` with `status TEXT AS SignedPreKeyStatus` (`PENDING`, `ACTIVE`, `RETIRED`)
  plus `activated_at`, `retired_at`, `published_at` (nullable `Instant`s); partial unique index: one `ACTIVE` per
  device.
- `devices`: drop `current_signed_prekey_id` (the `ACTIVE` row is the single source).
- Migration: existing `is_active = 1` rows → `ACTIVE` with `activated_at = created_at` (or migration time for chain
  rows stored with `DISTANT_PAST`); other rows deleted.
- `SignedPreKeyStatus` lives with its owner (`orchestrator/identity`), mapped by a column adapter.

**Crypto**

- `IdentityProvisioning.provisionSignedPreKey()` writes the row as `PENDING` (via `LocalIdentityStore`), not active.
  Fix `LocalIdentityStore.insertSignedPreKey` accordingly (today it inserts a second active row).
- New `crypto/identity/SignedPreKeyRotation` (interface + `Default*`):
  - `dueRotation(now): SignedPreKey?` — returns the unpublished `PENDING` SPK if one exists, else creates one when the
    `ACTIVE` SPK's `activated_at` is older than `signedPreKeyRotation`, else null.
  - `markPublished(id, now)`.
  - `pruneRetired(now)` — for local `RETIRED` rows past `retiredSignedPreKeyRetention`: delete the keyring slot, then
    the row.
- `LocalKeys.getCurrentLocalSignedPreKey` reads the `ACTIVE` row only.
- `SessionBootstrap.bootstrapInitiator` keeps resolving the current SPK; the responder maps a missing local SPK to
  new `CryptoSessionException.UnknownSignedPreKey` (instead of `CryptoException.MissingKey`).
- `ProtectionException.mapCryptoSessionException`: `UnknownSignedPreKey` → a `PERMANENT` verdict
  (`SessionViolation` or a dedicated class with `PERMANENT` disposition).
- `DefaultCryptoSessionManager.encryptMessageUnderLock`: when the canonical session is an initiator with
  `recvMessageNumber == 0` and `meta.handshakeSpkId` ≠ the peer's current SPK id (`PeerKeys`), supersede it and
  bootstrap the next generation.
- `CryptoSessionConfig`: `signedPreKeyRotation = 30.days`, `retiredSignedPreKeyRetention = 7.days`, with `require`
  checks; `wiring/ConfigInvariants`: retention > `binaryEnvelopeLifetime` and > `fileTransferTtl`.

**Orchestrator** — `SignedPreKeyPublisher` (maintenance task, e.g. under `orchestrator/runtime/identity`):
`dueRotation` → if not yet published, `publishSetSignedPreKey` → `markPublished`. A publish refused for
`FrontierUnavailable` is retried next tick. Wired into `MaintenanceScheduler` beside `CryptoMaintenance`, which calls
`pruneRetired`.

**Data ownership**: guide §4 `signed_prekeys` writers become "the global fold; this device's own rows at setup and
rotation (`LocalIdentityStore`)".

**Tests**

- Fold: valid self-rotation becomes current; rotation authored by another device ignored; by a banned/sealed device
  ignored; bad signature ignored; two rotations → last in canonical order wins; concurrent replicas converge.
- Projector: peer rotation replaces the peer row; local rotation retires the old row and activates the pending one.
- Rotation service: due/not-due, restart with an unpublished `PENDING` row republishes it, prune deletes keyring slot
  and row only past retention.
- Manager: initiator with an unreplied session resets after the peer's SPK changes; a replied session does not;
  responder with an unknown SPK id throws `UnknownSignedPreKey` and the protection layer reports `PERMANENT`.
- End-to-end (two managers + shared directory): Bob rotates and prunes; Alice, after learning the new SPK, re-bootstraps
  and Bob decrypts.
- `ConfigInvariants` rejects a retention ≤ the envelope lifetime or file TTL.

**Docs**: `global events.md` — event table row, §2 rule, remove the pointer bullet; `e2ee.md` — mark SPK rotation
built; guide §4 writers row and §8.

**Done when** a device rotates on its timer, peers pick up the new SPK from the chain, and no handshake gets stuck
across a rotation.

---

## Phase 4 — OPKs reserved for the next session — ✅ Done (2026-12-02)

As built, where it differs from the plan below: the store reserves through `offerFor(peer): OpkOffer`, which reads
only the database row once a key is reserved (it runs on every encrypt; the keyring is touched only when reserving
and when a bootstrap needs the private half); `findReserved` drops a reservation whose keyring half is missing, so a
fresh key gets offered and the initiator's stale-offer rule recovers; consumption rides on
`CryptoSessionStore.save(record, consumedOneTimePreKey)`; `RatchetInnerPlaintext.ENCODED_OVERHEAD` grew to 141 bytes
(the worst-case offer), so the derived max inner plaintext shrank by 136 bytes.

**Wire**

- `InnerSessionControl.OpkOffer(opkId: String, opkPublicKey: ByteArray)` (no epoch, generation or binding);
  codec round trip and decode bounds in `CryptoWireLimits`.
- `X3dhWireInfo.mode = FOUR_DH` + `oneTimePreKeyId` on 4-DH first flights.

**Schema** (`Crypto.sq`, next migration)

- New `one_time_prekeys (opk_id PRIMARY KEY, reserved_for TEXT AS PeerId NOT NULL, public_key, status, created_at)`
  with statuses `RESERVED`, `CONSUMED` and a partial unique index: one `RESERVED` per `reserved_for` (phase 2 dropped
  the old table). The vault wipe enumerates its ids again for keyring cleanup.
- New `peer_one_time_prekeys (peer_device_id PRIMARY KEY, opk_id, public_key, received_at)` — crypto-owned.
- Guide §4: add both to the crypto rows.

**Crypto**

- `OpkRepository` rewritten: `reservedFor(peer): LocalOneTimePreKey` (returns the reservation, creating it if
  absent), `consumeIn(transaction, id, peer)` (checks `RESERVED` and `reserved_for == peer`), `finishConsumed()`
  (delete keyring slots and rows of `CONSUMED` keys), `forgetPeer(peer)`.
- Make consume + session save one transaction: either give `CryptoSessionStore` a `saveBootstrapped(record,
  consumedOpk)` or let both stores share a transaction runner; then delete the keyring slot and the row.
- New `PeerOpkStore` (`peer_one_time_prekeys`): `store(peer, offer)`, `take(peer)`, `forget(peer)`.
- Manager encrypt path: attach `OpkOffer(reservedFor(peer))` on every outbound frame.
- Manager decrypt path: on a decrypted `OpkOffer`, check `opkId` derives from `opkPublicKey`; store it; if the
  canonical session is our unreplied `FOUR_DH` initiator built with a different OPK, supersede it (next encrypt
  bootstraps with the new key).
- `SessionBootstrap` initiator: take the stored offer → `FOUR_DH` with current SPK + OPK, else `THREE_DH`. Responder:
  `FOUR_DH` → `consumeIn` or throw `CryptoSessionException.UnknownOneTimePreKey` (→ `PERMANENT`).
- `CryptoMaintenance`: `finishConsumed()`; the phase-1 banned-peer sweep also calls `forgetPeer` on both stores.

**Tests**

- Offer round trip; Alice's second session (after idle supersede) is `FOUR_DH` and Bob decrypts it; Bob's OPK
  private is gone from the keyring after use and a fresh one is offered.
- Duplicate first flight does not consume twice; tie-break loser keeps or re-offers the key; OPK reserved for another
  device is refused; an unreplied 4-DH session plus a different offer triggers a re-bootstrap; crash between consume
  and keyring delete is finished by maintenance; banned peer's reservation and stored offer are deleted.
- Negative tests per governance: forged `opkId` ignored, `UnknownOneTimePreKey` reported `PERMANENT`.

**Docs**: `e2ee.md` — mark the OPK design built, rewrite the test-coverage tables and backlog item 5/6.

**Done when** every session after the first between two devices starts with a 4-DH first flight, and no OPK private
key outlives its handshake.

---

## After all phases

- Run `/maister:standards-update` for `standards/protocol/e2ee.md` (session epochs, epoch-2 SPK pin, OPK lifecycle,
  "SPK rotation is deferred") and `standards/testing/governance-tests.md` (E2EE required-test matrix names epoch-2
  tests).
- Remove the "Design change pending" note at the top of `e2ee.md` and the superseded Session model text.
