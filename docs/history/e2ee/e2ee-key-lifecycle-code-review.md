# Code Review Report — E2EE key lifecycle (phases 1–4)

**Date**: 2026-12-02
**Path**: `core/src/commonMain` on branch `e2ee-redesign`, diff `4e20931c..73d7f443` (commits a47f861e..73d7f443)
**Scope**: all (quality, security, performance, best practices)
**Status**: ⚠️ Issues Found (no critical issues)

Grounding: docs/modules/e2ee.md "Key lifecycle (design, 2026-12-01)", docs/history/e2ee/e2ee-key-lifecycle-plan.md (as-built notes),
docs/guide.md, .maister/docs/standards (layering, data ownership, delivery, concurrency, persistence).

## Summary
- **Critical**: 0 issues
- **Warnings**: 6 issues
- **Info**: 11 issues

What holds up (checked, no finding):
- `UnknownSignedPreKey` / `UnknownOneTimePreKey` → `SessionViolation` (PERMANENT); `NoSession`, `HandshakeRequired`,
  `HandshakeMismatch` stay DEFER; a missing SPK keyring half stays `CryptoException.MissingKey` → DEFER. The `when` is
  exhaustive with no `else` (vocabularies standard).
- OPK consumption is written in the same SQL transaction as the responder session (`DefaultCryptoSessionStore.save`,
  line 77); keyring delete comes after, and a crash in between leaves a `CONSUMED` row that `finishConsumed` sweeps.
- The responder checks `reserved_for == sender` and `RESERVED` before using an OPK; the initiator checks that the
  offered id derives from the offered key. The duplicate 4-DH first-flight fallback leads to a `Replay` → `Duplicate`.
- The fold rule for `SetSignedPreKey` runs after the author-cut gate (walk and carried bans), needs an ACTIVE shadow
  author and verifies the device-key signature. A re-`AddDevice` cannot reset `signedPreKeyNodeId` (first add wins).
- Migrations 7/8/9: the rebuilt column order matches `Crypto.sq` / `Identity.sq`, which matters because generated
  `SELECT *` mappers read columns by position. Migrations run with foreign keys off, and `PRAGMA foreign_key_check`
  runs before the version is bumped.
- Layering: the orchestrator imports crypto (`SignedPreKeyStatus`, `SignedPreKeyRotation`) and crypto imports nothing
  from the orchestrator. guide.md §4 now lists the new tables' owners.

## Critical Issues

None.

## Warnings

### W1 — A stored peer offer can be an already-consumed OPK, and the 4-DH first flight then fails PERMANENT
**Location**: `crypto/e2ee/manager/DefaultCryptoSessionManager.kt:140-152` (`acceptOpkOffer`),
`crypto/store/DefaultPeerOneTimePreKeyStore.kt:19` (`store` = `INSERT OR REPLACE`),
`crypto/e2ee/session/SessionBootstrap.kt:38` (`take`)
**Category**: correctness / delivery liveness

The latest offer *received* wins, not the latest offer *issued*. Two ways a consumed key ends up stored again:
1. **Normal flow.** Alice bootstraps gen n with Bob's offer X, and `take` deletes it. Any Bob message that was already
   in flight (sent before Bob opened gen n) carries X again, so Alice stores X a second time. If Bob then opens gen n
   but does not reply (nothing to say), Alice's stored offer stays X. On the next bootstrap (for example the stale-SPK
   reset after Bob rotates, while gen n is still unreplied) Alice runs 4-DH with X. Bob has consumed X, so he throws
   `UnknownOneTimePreKey` → PERMANENT. Alice's messages are NACKed until some Bob→Alice message carries Bob's new
   reservation and triggers the stale-offer reset.
2. **Late or reordered delivery.** A message decrypted from a skipped key, or on an older superseded session, can
   carry an even older offer W. That overwrites a newer offer, and if Alice's canonical session is an unreplied 4-DH one,
   it supersedes a good session (`handshakeOpkId != offer.id`). This adds churn and another PERMANENT round.

Recovery depends on Bob sending to Alice. A router sync ask that is E2EE-protected probably covers this, but nothing in
crypto guarantees it. 3-DH sessions never get stuck this way.
**Recommendation**: Remember the OPK id last *taken* per peer (a column on `peer_one_time_prekeys`, or keep the row
with a `used` flag) and ignore offers carrying that id. Optionally, only accept an offer, or reset on it, when it
arrives on the canonical session or the highest generation. Add a test: offer re-stored after `take`, then a stale-SPK
reset must not produce a 4-DH handshake on the consumed key.
**Fixable**: false (design-level choice)

### W2 — A keyring miss (including a transient keyring error) permanently destroys an OPK reservation
**Location**: `crypto/store/DefaultOneTimePreKeyStore.kt:45-53` (`findReserved`), `crypto/store/DefaultKeyStore.kt:38`
**Category**: correctness / security hygiene

`DefaultKeyStore.getKey` returns `null` for *any* failure (`runCatching { … }.getOrNull()`): a locked Secret Service,
a D-Bus timeout or a missing entry all look the same. `findReserved` treats `null` as "key gone forever", deletes the
reservation row and lets the handshake fail PERMANENT. The SPK path treats the same condition as `MissingKey` → DEFER.
After a transient error:
- the 4-DH first flight is NACKed permanently;
- the private half is still in the keyring, but no row names it, so it is never deleted (see W3/I2);
- the initiator only recovers after Bob's next message (W1).
**Recommendation**: Let `KeyStore.getKey` tell "absent" apart from "unavailable" (throw on backend errors, return null
only on a confirmed miss). Map "unavailable" to DEFER, as `LocalKeys.findLocalSignedPreKey` already does, and drop
the reservation only on a confirmed miss.
**Fixable**: false

### W3 — A failed keyring delete is swallowed and the row is deleted anyway, leaving private keys behind untracked
**Location**: `crypto/store/DefaultOneTimePreKeyStore.kt:76-78` (`delete`),
`crypto/identity/SignedPreKeyRotation.kt:60-61` (`pruneRetired`), `crypto/store/DefaultKeyStore.kt:58-61`
**Category**: security (forward secrecy)

The design's guarantees ("no OPK private key outlives its handshake"; a retired SPK deleted after the grace period so
captured first flights can no longer be opened) depend on the keyring delete succeeding. `deleteKey` swallows every
failure (`getOrDefault(false)`) and returns `Unit`. Callers then delete the DB row, and that row is the only record of
the slot name: the OS keyring cannot be enumerated, and the wipe lists prekey slots from the DB (`VaultGraph.prekeySlots`).
After one failed delete, the private half stays in the keyring indefinitely and nothing retries.
"Keyring first, then row" covers crashes, not silent failures.
**Recommendation**: Have `deleteKey` report the outcome (throw, or return a Boolean the callers check). Keep the row,
for example in `CONSUMED` / `RETIRED`, until deletion is confirmed, so the next maintenance tick retries.
**Fixable**: true

### W4 — Table-rebuild migrations 7 and 8 are not atomic; a crash part-way leaves the database unopenable
**Location**: `persistence/DatabaseInitializer.kt:37-40`; `sqldelight/.../7.sqm`, `8.sqm`
**Category**: best practices / data safety (pre-existing mechanism, new destructive migrations)

`schema.migrate` runs each statement in autocommit, and `user_version` is set only at the end. If 8.sqm crashes after
`DROP TABLE signed_prekeys` and before the `RENAME`, the next start re-runs from version 7. `CREATE TABLE
crypto_sessions` in 7.sqm (no `IF NOT EXISTS`) then fails, and the same happens to `signed_prekeys_rebuilt` in 8. The
store no longer opens, and the local device's only SPK row survives only inside `signed_prekeys_rebuilt`. A
`foreign_key_check` failure has the same effect: the migrations are already applied but the version is not bumped.
3/5/6.sqm use the same pattern, so the issue predates this branch, but 8.sqm rebuilds the identity tables.
**Recommendation**: Turn foreign keys off (this must happen outside a transaction), then run `migrate` plus
`foreign_key_check` inside one `driver` transaction and commit only when the check is clean. SQLite DDL is
transactional.
**Fixable**: true

### W5 — Inbound handshake generations are compared against the canonical session's generation regardless of role (pre-existing; the new reset paths make it more likely)
**Location**: `crypto/e2ee/policy/SimultaneousInitPolicy.kt:189-196`, `DefaultCryptoSessionManager.kt:298-299`,
`DefaultCryptoSessionManager.kt:164-166`
**Category**: correctness

`frame.sessionGeneration` counts the *peer's* INITIATOR sessions, but it is compared with the local canonical
session's generation, which may be our own INITIATOR counter or a RESPONDER generation. The two counters are
independent, so a new handshake with generation ≤ the other side's canonical generation is not bootstrapped. It falls
into `decryptWithExistingSession` → `NoSession` (DEFER until expiry). Examples:
- simultaneous init with unequal generations;
- a peer re-bootstrapping after idle supersede while our canonical session is our own higher-generation initiator.

`nextSessionGeneration` is also derived from stored rows, so pruning superseded rows can make a generation be reused.
The duplicate-first-flight fallback then matches an old RESPONDER row with the same number and reports `NoSession`
(DEFER) instead of `UnknownOneTimePreKey` (PERMANENT).

This branch adds two more initiator re-bootstrap triggers (stale SPK, stale offer), and each one bumps only the
initiator counter, so the counters drift apart faster.
**Recommendation**: Compare inbound handshakes only against the latest RESPONDER generation for that peer. Keep a
persistent per-peer high-water mark for the initiator counter so pruning cannot reuse a generation. Add a test with
unequal generations.
**Fixable**: false

### W6 — Every inbound message now pays a second full session load plus a write
**Location**: `DefaultCryptoSessionManager.kt:140-152` (`acceptOpkOffer`)
**Category**: performance

Every decrypted message carries an offer (`WithOpkOffer` is the only inner kind sent), so each decrypt also runs:
- a SHA-256;
- `loadActiveCanonical`, which is `loadSessions`: every session row for the peer joined with up to 256 skipped keys
  each;
- an `INSERT OR REPLACE` into `peer_one_time_prekeys`.

This comes on top of `save()`, which already loads the sessions twice (`demoteOtherCanonicalSessions` and
`CryptoSessionCanonicalInvariant.ensure`). The extra load and write happen even when the offer did not change, which
is almost always the case. It is acceptable at 20–40 devices, but it is pure overhead on a hot path.
**Recommendation**: Skip the work when the stored offer already has this id (one PK lookup). Pass in the record the
decrypt path already loaded instead of loading it again, and only run the reset check when that record is an unreplied
FOUR_DH initiator.
**Fixable**: true

## Informational

- **I1 — Encrypt path cost** (`DefaultCryptoSessionManager.kt:88-110`). Each encrypt adds one indexed SELECT
  (`offerFor`, served by the partial unique index) and about 136 bytes of plaintext (`ENCODED_OVERHEAD` 5 → 141; the
  limit is derived, so the chaining holds). Unreplied initiator sessions also read the peer's active SPK. On a new
  reservation, `offerFor` writes to the OS keyring while holding the per-peer lock (once per peer per consumption).
  Acceptable.
- **I2 — Orphaned OPK keyring entry on a crash** (`DefaultOneTimePreKeyStore.kt:33`). A crash between `putKey` and
  `insertOneTimePreKey` leaves a private key no row names. `ids()` (the wipe) and maintenance never see it. This is
  rare, and the same root issue as W3.
- **I3 — Ban sweep runs outside the per-peer lock** (`CryptoMaintenance.kt:40-42`). A decrypt for that peer that is
  already running can `save` its session after `deletePeer`, bringing it back until the next tick. The impact is low
  because the router already drops banned sources. Taking the per-peer lock in the sweep (or exposing it) would close
  the gap.
- **I4 — `SetSignedPreKey.publicKey` length is not validated** (`protocol/envelopes/GlobalEventPayload.kt:381`, which
  allows 1..256 bytes; `EncryptionPublicKey` has no size check). A device can publish a validly signed key that is not
  32 bytes. Every peer's X3DH to it then fails (encrypt → `EncryptNotReady`, DEFER forever). Only the author can do
  this, so it can only lock out its own device, but the data-types standard asks for fail-fast typed keys. Check
  `size == 32` as a protocol constant in decode or in the fold rule. Related, and already true before this branch: the
  SPK signature is Ed25519 over the raw key bytes with no domain-separation label, the same binding `AddDevice` uses.
- **I5 — A malformed offer rejects the whole message**
  (`CryptoWireCodec.kt:191-193`). A blank id makes `OneTimePreKeyId(...)` `require` fail after the ratchet
  decrypted. The decrypt then maps to `AuthenticationFailed` (PERMANENT), although the design says an invalid offer is
  ignored. Only an authenticated peer can send this. Consider decoding the offer leniently, for example as `null`.
- **I6 — `RatchetInnerPlaintext.Payload` is never produced in production** (`CryptoWireCodec.kt:145`). Every encrypt
  sends `WithOpkOffer`. Remove the variant, or document why decode keeps it (minimal-implementation standard).
- **I7 — Migration 8 assumes at most one `is_active = 1` row per device** (`8.sqm`). If any device had two,
  `CREATE UNIQUE INDEX signed_prekeys_one_active_per_device` would abort the migration, which W4 makes unrecoverable.
  No current code path produces two (`provisionSignedPreKey` had no callers), so this is defensive only. Dropping
  inactive local rows also stops anything from tracking their keyring halves.
- **I8 — Re-activating a pruned local SPK** (`DefaultIdentityStore.kt:644`). If the fold names an own SPK whose row
  was already pruned, which only happens on a canonical-order change, the code inserts an ACTIVE row with no private
  half and `activatedAt = now`. Handshakes then DEFER on `MissingKey`, and rotation is postponed a full period. This is
  unlikely because a device's own events are causally ordered. Logging it, or treating it as due for rotation, would
  make it visible.
- **I9 — The projector commit writes the SPK for every device on every commit** (`GlobalEventProjector.kt:642`). Each
  call is one transaction and two SELECTs, and is a no-op when the SPK is unchanged. That is fine at about 60 devices.
- **I10 — The affected-row count of `markOneTimePreKeyConsumed` is not checked** (`DefaultCryptoSessionStore.kt:77`).
  Correctness relies on the per-peer lock plus `findReserved`. Checking the count (and rolling back on 0) would make
  "a key opens one session only" hold even if a future caller bypasses the lock.
- **I11 — The stale-SPK reset also fires when the peer has opened the session but not replied.** This costs a
  generation bump and supersede, and the design accepts it. Mentioned only because it feeds W5.

## Metrics
- Max function length (changed code): ~70 lines (`decryptFromInboundHandshake`, `DefaultCryptoSessionManager.kt:154-225`)
- Max nesting depth: 3 levels
- Potential vulnerabilities: 2 (W3 forward-secrecy leak on silent keyring failure; W2 reservation loss on transient failure)
- N+1 query risks: 1 (W6 repeated `loadSessions` per message; per-device SPK upsert on commit, I9, is bounded)

## Prioritized Recommendations
1. W3: make keyring deletion failures visible and keep rows until deletion is confirmed. The forward-secrecy
   guarantee rests on it.
2. W2: separate "keyring unavailable" (DEFER, keep the reservation) from "key absent".
3. W1: refuse to re-store an OPK id already taken for that peer, and test the "stale-SPK reset after a re-stored
   offer" case.
4. W4: wrap migrations and the FK check in one transaction before more table rebuilds ship.
5. W5: compare inbound handshake generations against the RESPONDER lane only, and keep a persistent initiator
   high-water mark.
6. W6: short-circuit `acceptOpkOffer` when the offer is unchanged, and reuse the loaded record.
7. Info items as cleanup: I4 key-length check, I5 lenient offer decode, I6 dead `Payload` variant, I3 lock in the
   ban sweep.

## Resolution (2026-12-02)

| Item | Resolution |
|------|------------|
| W1 | `peer_one_time_prekeys` keeps a used offer (`taken`), and `acceptOpkOffer` ignores any offer one of our stored initiator sessions already used (copies of an offer are younger than the content lifetime, which superseded sessions outlive). A late older offer is ignored the same way. |
| W2 | `KeyStore.lookupKey` returns `Found` / `Absent` / `Unavailable`; "absent" needs the database-master-key slot to read back. `findReserved` drops a reservation only on `Absent` and throws `CryptoException.KeyringUnavailable` (DEFER) on `Unavailable`. |
| W3 | `KeyStore.deleteKey` returns whether the key is gone (deleted or confirmed absent). OPK and retired-SPK rows are deleted only after that, otherwise the next maintenance tick retries. |
| W4 | `DatabaseInitializer` runs migrate, `foreign_key_check` and the `user_version` bump in one transaction (foreign keys off before it, back on in `finally`). |
| W5 | An inbound handshake is compared only with our latest RESPONDER generation. The tie-break applies only to a true simultaneous start (our initiator unreplied); an established initiator session the peer abandoned is superseded. A new `crypto_session_generations` high-water mark makes our initiator generations never reuse a number after pruning. The duplicate-first-flight fallback is gone: a stored responder row means no re-bootstrap. |
| W6 | An unchanged offer costs one primary-key lookup (`latestOfferId`); the session load runs only when the offer changes. |
| I3 | `CryptoPeerLocks` is shared by the session manager and `CryptoMaintenance`, which sweeps each peer under its lock. |
| I4 | The fold ignores a `SetSignedPreKey` whose key size differs from the author device's encryption key. |
| I5/I6 | A malformed offer decodes as `Payload` (message kept, offer dropped); `Payload` is documented as that form. |
| I7 | 8.sqm keeps only the newest active row per device. |
| I8 | Activating our own SPK with no stored row logs a warning. |
| I10 | Saving with a consumed OPK that was not `RESERVED` throws `UnknownOneTimePreKey` and rolls the session back. |
| I1, I2, I9, I11 | Accepted as described (I2: an orphaned keyring entry from a crash between `putKey` and the insert holds a key that was never offered, so it protects nothing and exposes nothing). |
