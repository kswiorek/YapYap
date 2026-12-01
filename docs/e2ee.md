# YapYap E2EE Architecture & Security Notes

This document describes the current 1-on-1 end-to-end encryption (E2EE) stack, intentional design choices, implemented
hardening, and known gaps to address before building further protocol features on top.

Related diagrams:

- [`e2ee diagram.mmd`](e2ee%20diagram.mmd) — high-level X3DH + Double Ratchet flow
- [`x3dh diagram.mmd`](x3dh%20diagram.mmd) — X3DH handshake detail

Primary implementation locations:

| Area                  | Package / type                                                                  |
|-----------------------|---------------------------------------------------------------------------------|
| X3DH                  | `org.yapyap.crypto.e2ee.session.X3dhHandshake`                                  |
| Double Ratchet        | `org.yapyap.crypto.e2ee.session.DoubleRatchetSession`                           |
| Session bootstrap     | `org.yapyap.crypto.e2ee.session.SessionBootstrap`, `Epoch2Upgrade`              |
| Session orchestration | `org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager`                    |
| OPK store             | `org.yapyap.crypto.store.DefaultOpkRepository`                                  |
| OPK offer binding     | `org.yapyap.crypto.e2ee.policy.OpkOfferBinding`                                 |
| Crypto housekeeping   | `org.yapyap.crypto.e2ee.maintenance.CryptoMaintenance`                          |
| Wire codec            | `org.yapyap.crypto.e2ee.session.CryptoWireCodec` (`SessionWireFrame`, …)        |
| Envelope integration  | `org.yapyap.protection.envelope.RatchetSealer` (and the `Ratchet*Protection`s)  |
| Persistence           | `org.yapyap.crypto.store.DefaultCryptoSessionStore`                             |
| Peer / local keys     | `org.yapyap.crypto.identity.PeerKeys`, `LocalKeys`, `IdentityProvisioning`      |

> **Design change pending (2026-12-01).** The [key lifecycle](#key-lifecycle-design-2026-12-01) section is the
> design of record for signed-prekey rotation and one-time prekeys. It replaces the epoch-2 upgrade described under
> [Session model](#session-model), which stays documented below until the change lands. Implementation plan:
> [`e2ee-key-lifecycle-plan.md`](e2ee-key-lifecycle-plan.md).

---

## End-to-end encryption path

```
Router.sendMessage
  → RatchetMessageProtection.seal (RatchetSealer)
    → DefaultCryptoSessionManager.encryptMessage
      → X3DH bootstrap (first contact, epoch 1)
      → DoubleRatchetSession.encrypt
    → SessionWireFrame.encode → BinaryEnvelope content
  → BinaryEnvelope (MessageHeader: origin, final target) signed by the hop (HopProtection)
  → Tor / WebRTC
```

On receive, the path is reversed: verify the hop signature, decode `SessionWireFrame`, bootstrap session from
`outerHandshake` if needed (with the origin's session), Double Ratchet decrypt, decode inner application bytes. A
frame opened before (`CryptoSessionException.Replay`) is a duplicate — the same content by two routes — and is
ACKed, not refused ([`envelope-redesign.md`](envelope-redesign.md) §3.3).

### Layer responsibilities

| Layer               | Protects                                                | Observable on the wire                                |
|---------------------|---------------------------------------------------------|-------------------------------------------------------|
| `BinaryEnvelope`    | Routing, dedup, delivery; hop integrity (Ed25519)       | Hop header, routing header (origin, final target)     |
| `SessionWireFrame`  | Session epoch, optional X3DH wire info                  | The envelope's content                                |
| `RatchetCiphertext` | Message confidentiality + header integrity (AEAD + AAD) | DH pubkey, counters in ratchet header; body encrypted |

---

## Session model

### Epochs

YapYap uses **session epochs** per peer device pair:

| Epoch | X3DH mode | Purpose                                                                                  |
|-------|-----------|------------------------------------------------------------------------------------------|
| **1** | 3-DH      | First contact while responder may be offline. No one-time prekey (OPK) required upfront. |
| **2** | 4-DH      | Optional upgrade after responder offers an OPK in-band over the epoch-1 ratchet.         |

This is **not** a byte-for-byte Signal Protocol implementation. It is a serverless, offline-first adaptation for a small
trusted mesh without a central prekey bundle server.

### Roles

- **Initiator** — sends the first message in an epoch; attaches `outerHandshake` on each send until the peer has
  replied (`recvMessageNumber == 0` on the initiator session).
- **Responder** — bootstraps from `outerHandshake` on first inbound message for that epoch.

### Session generation

Within each `sessionEpoch`, a **`sessionGeneration`** counter distinguishes successive cryptographic sessions with the
same peer (e.g. after idle supersede). Each generation is stored as a separate `crypto_sessions` row so superseded
ratchet state is retained for late decrypt until pruned.

### Epoch-2 upgrade flow

1. Alice (initiator) sends epoch-1 message with 3-DH `outerHandshake`.
2. Bob (responder) decrypts, bootstraps epoch 1.
3. Bob's outbound epoch-1 messages include `InnerSessionControl.OpkOffer` (when
   `SessionUpgradePolicy.OFFER_OPK_ON_FIRST_EPOCH1_REPLY` is enabled) — same OPK re-offered until epoch 2 is confirmed,
   not only on the first reply.
4. Alice decrypts the offer on the **canonical active** epoch-1 initiator session, verifies `sessionBinding`, and
   creates a **pending** epoch-2 initiator session (`SessionStatus.PENDING`) with a fresh ephemeral key pair.
5. Alice keeps encrypting epoch-1 until she decrypts a **subsequent** epoch-1 message from Bob (promotes pending →
   `ACTIVE`); then outbound uses `sessionEpoch = 2` with a new 4-DH `outerHandshake`.
6. Bob bootstraps epoch 2 on first inbound epoch-2 frame, consuming the offered OPK. If OPK bootstrap fails (missing
   offer, consume failure, SPK mismatch), decrypt fails for that frame only and epoch-1 continues; Bob keeps re-offering
   until upgrade succeeds.

**Fail-soft OPK policy:** Bob skips `OpkOffer` attachment when OPK allocation/mark fails; Alice ignores invalid offers.
Both sides can stay on 3-DH indefinitely.

---

## Conscious design choices

These are intentional tradeoffs for YapYap's architecture, not bugs.

### 3-DH first, 4-DH later

Signal prefers 4-DH on first contact when an OPK is available from a bundle server. YapYap has **no server**, so OPKs
are not published in advance. Starting with 3-DH allows:

- encrypted first message to an offline peer via Tor store-and-forward,
- OPK delivery in-band once the responder is online,
- upgrade to 4-DH without redesigning the transport layer.

### Cleartext `outerHandshake`

X3DH public material (ephemeral key, signed prekey ID, epoch, mode) is sent in `SessionWireFrame.outerHandshake`,
outside the ratchet ciphertext. This matches the fundamental constraint of X3DH: the responder must see DH public keys
to derive the shared secret. The block is **not confidential**. On a direct send the hop signature is the origin's and
covers it; on a relayed one the hop signature is the relay's, so the origin's authorship rests on the handshake and
ratchet themselves: a frame decrypts only under keys derived from the origin's identity key, which a relay never holds,
so tampering yields a decrypt failure, never a forgery.

### Identity binding via routing layer (planned)

The handshake wire format does not include the initiator identity encryption key (IK). Session establishment currently
trusts the routing header's `origin` / roster lookup via `PeerKeys`. A future **signed encrypted DAG roster** will
provide trustworthy device routing metadata.

### Immutable device identity (no IK rotation)

`device_id` is derived from the device **signing** public key (`peerIdFromPublicKey`). Signing and encryption identity
keys are fixed at provision time and are **not rotated in place** on an existing device record.

| Situation                                                  | Policy                                                                                                                                                              |
|------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| New keys for a user                                        | **New device** — new `device_id`, new roster entry, fresh X3DH sessions                                                                                             |
| Compromise / distrust                                      | **Ban or retire** the old device; stop routing to it; `crypto_sessions` for that `peer_device_id` become irrelevant and are pruned via housekeeping / explicit wipe |
| In-place IK/encryption key replacement on same `device_id` | **Unsupported** — indistinguishable from roster MITM without a heavy re-trust flow                                                                                  |

Mid-device **SPK** rotation is a separate concern (see [Key lifecycle](#key-lifecycle-design-2026-12-01)). Session
`sessionGeneration` bumps handle crypto-session lifecycle only, not identity rotation.

### Custom KDF labels

X3DH and Double Ratchet use YapYap-specific HKDF `info` strings (`YapYapX3DH`, `YapYapDR_RK`, `YapYapDR_CK`). This is
not libsignal-compatible but is acceptable for an internal protocol.

### Signal-aligned ratchet bootstrap

After X3DH, the initiator’s **first ratchet sending key** is the X3DH ephemeral (`EK_A`), not a separately generated
key. The responder seeds the ratchet with its **signed prekey** (`SPK_B`) as local DH material. The first outbound
`RatchetCiphertext.dhPublicKey` therefore matches `outerHandshake.ephemeralPublicKey` (Signal/libsignal convention).

| Party     | Root key  | Initial local DH | Initial remote DH          | First ratchet header      |
|-----------|-----------|------------------|----------------------------|---------------------------|
| Initiator | X3DH `SK` | `EK_A`           | `SPK_B`                    | `EK_A` public             |
| Responder | X3DH `SK` | `SPK_B`          | `null` until first decrypt | peer’s `EK_A` from header |

Epoch-2 upgrade still uses a **fresh** ephemeral for 4-DH (
see [Fresh ephemeral on epoch-2 upgrade](#fresh-ephemeral-on-epoch-2-upgrade)).

**Tests:** `X3dhHandshakeTest.initiatorBootstrap_usesEphemeralAsLocalRatchetKey`,
`DoubleRatchetSessionTest.firstEncrypt_ratchetHeader_matchesX3dhEphemeral`,
`DefaultCryptoSessionManagerTest.epoch1_aliceFirstMessage_bobDecrypts`.

### `SessionUpgradePolicy`

`DefaultCryptoSessionManager` defaults to `SessionUpgradePolicy.NEVER`, and `NodeGraph` does not override it: the
epoch-2 upgrade never runs in production. It is not going to be enabled; the
[key lifecycle](#key-lifecycle-design-2026-12-01) design removes it (see
[why](#why-the-epoch-2-upgrade-goes)).

---

## Implemented hardening

### Ratchet header AEAD associated data (AAD)

`RatchetCiphertext` header fields (`dhPublicKey`, `messageNumber`, `previousChainLength`) are authenticated but not
encrypted. They are bound to the ciphertext body via ChaCha20-Poly1305 AAD:

- `RatchetCiphertext.headerAssociatedData()` — canonical header serialization (same layout as `encode()` minus the
  body).
- `DoubleRatchetSession.encrypt` / `decrypt` pass header AD to `CryptoProvider.encryptAead` / `decryptAead`.
- Skipped-message decrypt path also passes AAD.

Tampering with any header field causes AEAD verification failure rather than silent corruption.

**Tests:** `DoubleRatchetSessionTest` — `decrypt_rejectsTampered*` and
`decrypt_outOfOrder_rejectsTamperedHeaderOnSkippedMessage`.

### Fresh ephemeral on epoch-2 upgrade

`createEpoch2AsInitiator` generates a **new** ephemeral key pair for 4-DH. It does not reuse the epoch-1 ephemeral that
was already sent in cleartext in the first `outerHandshake`.

**Tests:** `DefaultCryptoSessionManagerTest.epoch2_aliceEncryptsBobDecrypts_afterOpkOffer` asserts epoch-2 ephemeral ≠
epoch-1 ephemeral.

### Session lifecycle (supersede & maintenance)

- **`ACTIVE` / `PENDING` / `SUPERSEDED`** — epoch-2 initiator rows start `PENDING` until promoted after the next inbound
  epoch-1 message; `latestEncryptEpoch` counts only `ACTIVE` rows. Abandoned `PENDING` epoch-2 rows are **deleted** by
  `DefaultCryptoHousekeeping` after `pendingEpoch2RetentionSeconds` (default 2 days, aligned with offer TTL).
  `markSuperseded` is used after simultaneous-init tie-break, peer reset (`sessionGeneration` bump), and idle canonical
  supersede.
- **Canonical invariant** — at most one `ACTIVE` canonical row per `(peer, sessionEpoch)`; partial unique index in
  `Crypto.sq`.
- **`sessionGeneration`** — on wire (`SessionWireFrame` + `X3dhWireInfo`) and in `CryptoSessionMeta`; new bootstrap
  bumps generation instead of overwriting superseded rows.
- **Retention** — superseded rows kept for `supersededRetentionSeconds` from supersede time (`updatedAtEpochSeconds`
  refreshed on `markSuperseded` / `markEpochSuperseded`), then deleted; idle canonical rows superseded after
  `canonicalIdleSupersedeSeconds`.
- **Epoch-1 reset** — starting a new epoch-1 generation calls `markEpochSuperseded(peer, epoch = 2)`.
- **Epoch-2 confirmation** — `onEpoch2Confirmed` marks all epoch-1 rows `SUPERSEDED` when epoch 2 is successfully
  decrypted: on responder bootstrap (first inbound epoch-2 frame) and on initiator decrypt of the peer's first epoch-2
  reply. Superseded epoch-1 rows remain decryptable until retention prune.

**Tests:** `DefaultCryptoSessionManagerTest` — simultaneous init, handshake re-attach, idle supersede,
`sessionGeneration` round-trip, superseded late decrypt, per-generation prune, epoch-2 confirmation supersede.

### Other solid foundations

- X3DH DH term ordering (DH1–DH4) per standard construction
- Signed prekey signature verification in `PeerKeys.resolvePeerPreKeyBundle`
- Double Ratchet with out-of-order support (`skipMessageKeys`, `MAX_SKIP = 256`); skipped keys keyed by
  `(remoteDh, messageNumber)`; superseded DH chains tombstoned via `RatchetSkippedKeyId.SUPERSEDED_DH_CHAIN` in the same
  `skipped_message_keys` blob (no extra DB columns)
- Session state persistence (`crypto_sessions` table)
- Per-peer mutex in `DefaultCryptoSessionManager`
- OPK lifecycle (`OpkStatus`, offer TTL prune) in `DefaultOneTimePreKeyStore` + `DefaultCryptoHousekeeping`
- `OpkOffer` session binding (`OpkOfferBinding`) + canonical-only epoch-2 upgrade
- Envelope-level Ed25519 signing over the encrypted payload
- Transactional ratchet decrypt — snapshot rollback on failure, deferred skipped-key removal, stale-`messageNumber`
  replay guard; inbound generation reset deferred until first decrypt succeeds
- Wire decode bounds — `CryptoWireLimits` constants enforced in `ByteReader`/`ByteWriter` (max-size length-prefixed
  fields), session wire / ratchet / inner control decoders, skipped-keys persistence codec; outbound checks at encrypt
  and content open
- Immutable device identity — `device_id` tied to signing key; no in-place identity key rotation; revocation = ban
  device + provision new device

---

## Known gaps & recommended backlog

Prioritized items to address for a solid base (SPK rotation and the OPK redesign: [Key lifecycle](#key-lifecycle-design-2026-12-01)).

Status legend: **✅ Fixed** · **🟡 Partially fixed** · **⬜ Open**

### P0 — Critical (offline / Tor delivery)

#### 1. Simultaneous session initiation — ✅ Fixed

**Problem:** If Alice and Bob each send a first message before either receives the other's, both create **initiator**
epoch-1 sessions. When each later receives the other's first message, `bootstrapFromFrame` is skipped (session already
exists) but the local session has the **wrong role**. Decrypt fails.

**Common scenario:** Both users message each other while offline; both queues deliver "first messages" with
`outerHandshake`.

**Implemented:** Lexicographic device-id tie-break — lower ID becomes canonical **responder**; higher ID keeps canonical
**initiator**. Rogue duplicate rows marked `SUPERSEDED` when `supersedeRogueSessionsAfterSimultaneousInit` is enabled (
`CryptoSessionConfig`).

**Test:** `DefaultCryptoSessionManagerTest.epoch1_simultaneousInit_bothDecryptAndContinue`.

#### 2. Handshake only attached when `sendMessageNumber == 0` — ✅ Fixed

**Problem:** `shouldAttachOutboundWire` returned true only when the initiator's `sendMessageNumber == 0`. After the
first `encryptMessage` call:

- A **new** outbound message (new packet) does not include `outerHandshake`.
- If the first message was lost and the app sends again, the peer cannot bootstrap.
- If message 2 arrives before message 1, the peer cannot bootstrap.

**Note:** Outbox **retry of the same envelope** is safe — the payload is frozen at enqueue time and still contains the
handshake.

**Implemented:** `shouldAttachOutboundWire` attaches `outerHandshake` while the initiator has **`recvMessageNumber == 0`
** (peer has not yet replied on that session), for epoch 1 and 2.

**Tests:** `epoch1_firstMessageLost_secondMessageStillCarriesHandshake`,
`epoch1_message2ArrivesBeforeMessage1_bobBootstrapFromSecond`, `epoch1_stopsAttachingHandshake_afterPeerReply`.

#### 3. Wire metadata validation — ✅ Fixed

**Problem:** `bootstrapFromFrame` does not cross-validate:

- `frame.sessionEpoch == wire.sessionEpoch`
- `wire.mode` consistency with `frame.sessionEpoch`
- `signedPreKeyId` consistency against existing session meta on epoch-2 upgrade

**Implemented:**

- `frame.sessionEpoch == wire.sessionEpoch` — validated in `bootstrapFromFrame`.
- `frame.sessionGeneration == wire.sessionGeneration` — validated in `bootstrapFromFrame`.
- `wire.mode` vs epoch — enforced in `bootstrapEpoch1Responder` (`THREE_DH`) and `bootstrapEpoch2Responder` (`FOUR_DH`).
- **Epoch-2 SPK pin** — `bootstrapEpoch2Responder` requires `wire.signedPreKeyId == epoch1.meta.handshakeSpkId` before
  OPK consume (initiator already pins the same id via `createEpoch2AsInitiator`).

**Tests:** `epoch1_bootstrap_rejectsMismatchedWireSessionEpoch`, `epoch2_bootstrap_rejectsMismatchedSignedPreKeyId`.

**Deferred:** SPK rotation policy when `wire.signedPreKeyId` refers to a retired SPK on epoch-1 bootstrap or generation
reset (designed in [Key lifecycle](#key-lifecycle-design-2026-12-01): stale-SPK initiator reset, unknown SPK → `PERMANENT`).

---

### P1 — High (protocol lifecycle)

#### 4. Dual-epoch overlap not managed — ✅ Fixed

Epoch-2 upgrade is deferred: the initiator keeps sending epoch-1 until pending epoch-2 is promoted (after the next
inbound epoch-1 message post-offer). `latestEncryptEpoch` returns `2` only when epoch-2 is `ACTIVE`.

**Implemented:**

- `markSuperseded` / `markEpochSuperseded` wired in manager; peer session prune via `DefaultCryptoHousekeeping`.
- `loadActiveCanonical` returns only `ACTIVE` canonical rows; encrypt bootstraps a new session when canonical is
  superseded.
- `sessionGeneration` prevents overwriting superseded rows; late decrypt by generation.
- Peer maintenance: idle canonical supersede + superseded retention prune (via `DefaultCryptoHousekeeping`).
- Epoch-1 generation reset supersedes all epoch-2 rows for that peer.
- **Epoch-2 confirmation supersede** — `onEpoch2Confirmed` calls `markEpochSuperseded(peer, epoch = 1)` once epoch 2
  decrypt succeeds on that device (responder bootstrap or initiator first epoch-2 reply). Epoch 1 stays `ACTIVE` until
  then so late epoch-1 delivery still works during the upgrade window; after supersede, rows are retained for
  `supersededRetentionSeconds` (measured from supersede time) and remain decryptable until pruned.

**Tests:** `epoch2_aliceEncryptsBobDecrypts_afterOpkOffer` (responder),
`epoch2_confirmed_marksEpoch1SupersededOnInitiatorAfterPeerReply` (initiator),
`epoch2_supersedeEpoch1_retentionMeasuredFromSupersedeTime`, `epoch2_encryptDeferredUntilNextInboundAfterOffer`,
`epoch2_earlyEpoch2SendBeforePromote_recoversOnEpoch1`, `epoch2_bootstrapFailsSoft_missingOfferedOpk_staysOnEpoch1`,
`epoch2_skipsOpkOfferWhenOpkUnavailable`.

#### 5. OPK pool lifecycle — ✅ Fixed (offer TTL); pool provisioning deferred

When Bob sends `OpkOffer`, `oneTimePreKeyStore.allocate()` creates an OPK. If Alice never upgrades (or the offer is
lost), the OPK was previously never consumed and remained in the DB indefinitely.

**Implemented:**

- `OpkStatus` on `one_time_prekeys`: `ALLOCATED` → `OFFERED` → `CONSUMED`.
- `markOffered(opkId)` when attaching `OpkOffer`; `consume(opkId)` requires `OFFERED`.
- `offered_at_epoch_seconds` + `pruneExpiredOffers` (default retention `offeredOpkRetentionSeconds` = 2 days, aligned
  with message lifetime).
- `DefaultCryptoHousekeeping` prunes expired offers, clears dangling `offeredOpkId` on sessions, and runs peer session
  maintenance.

**Deferred:** bulk pool provisioning and replenish-when-low (future sprint).

**Review 2026-12-01 — superseded by the [key lifecycle](#key-lifecycle-design-2026-12-01) design.** Found while
reviewing the path (it is disabled in production, so none of these bite today):

- `consume` marks a key `CONSUMED` but never deletes its private half from the keyring; `pruneExpiredOffers` only
  removes `OFFERED` rows, so `CONSUMED` (and stranded `ALLOCATED`) keys stay forever — the key is not one-time.
- A re-offer reuses the OPK without refreshing `offered_at`, so the key is pruned two days after its *first* offer even
  while it is still being offered. An initiator that read a late offer builds a `PENDING` epoch-2 session, promotes it,
  and sends 4-DH frames the responder can no longer open (`OpkConsumeFailed` → `NoSession` → silent `DEFER`). The
  initiator never falls back to epoch 1, its session never idles while it keeps sending, and the pull path re-encrypts
  into the same session: the initiator → responder direction is stuck.
- `consume` commits before the session is persisted; a crash in between burns the OPK into the same stuck state.

**Tests:** `DefaultOneTimePreKeyStoreJvmTest`,
`DefaultCryptoSessionManagerTest.housekeeping_prunesExpiredOfferedOpkAndClearsSessionMeta`.

#### 6. OpkOffer binding — ✅ Fixed

Alice previously trusted `offer.opkPublicKey` from the decrypted control block without binding to the epoch-1 session.
Cryptographically, 4-DH fails if wrong, but cross-session confusion was possible (e.g. late offer from a superseded
generation).

**Implemented:**

- Extended `OpkOffer` with `sessionEpoch`, `sessionGeneration`, and `sessionBinding` (32-byte HKDF over handshake
  transcript: `handshakeSpkId` + initiator ephemeral public key + ordered peer ids + epoch/generation). Uses handshake
  material rather than ratchet root key, which diverges between initiator and responder after the first reply.
- Responder bootstrap stores `initiatorEphemeralPublicKey` from wire for binding on the Bob side.
- `maybeUpgradeToEpoch2` accepts offers only when decrypting on **canonical `ACTIVE` epoch-1 initiator** session with
  matching generation and valid `sessionBinding`; invalid offers are ignored (plaintext still delivered).
- Bob **re-offers the same OPK** on every epoch-1 outbound message until epoch-2 is confirmed (`loadOffered` +
  `offeredOpkId` reuse), supporting out-of-order delivery and delayed upgrade.

**Tests:** `DefaultCryptoSessionManagerTest` — `opkOfferBinding_matchesAcrossPeers`,
`epoch2_reoffersSameOpkOnSubsequentMessages`, `epoch2_ignoresOfferDecryptedOnSupersededGeneration`,
`epoch2_rejectsOfferWithInvalidBinding`; `innerPlaintext_withOpkOffer_roundTrip`.

#### 7. Sensitive key material in persistence — 🟡 Partially fixed (persistence); RAM wipe deferred

`crypto_sessions` stores:

- `initiator_ephemeral_private_key` — **not written** in session meta after X3DH bootstrap; external ephemeral buffers
  are zeroed once copied into ratchet `local_dh_private_key` (which holds `EK_A` until the first peer reply advances the
  ratchet). Public ephemeral is retained in meta for handshake re-attach and `OpkOffer` binding.
- `skipped_message_keys` — bounded in practice: per-step skip capped by `MAX_SKIP = 256`; superseded DH chains
  tombstoned and drained; idle session supersede + retention prune drops whole rows when unused.
- Full ratchet chain state (still at rest under SQLCipher; RAM wipe tracked separately below).

SQLCipher protects at rest. Persistence hardening:

- ~~Zeroing ephemeral private keys after epoch-2 bootstrap completes.~~ ✅ Initiator ephemeral private keys zeroed in RAM
  and omitted from persistence after 3-DH / 4-DH bootstrap.
- ~~Bounding persisted `skipped_message_keys` size.~~ ✅ Superseded receive DH chains tombstoned in the existing
  skipped-keys map; late decrypt on old chains; orphan superseded headers fail closed; markers pruned when chain
  drained; session rows pruned by housekeeping when idle/superseded.
- RAM wipe behavior (Sprint 7 goal) — ⬜ deferred.

**Tests:** `initiatorEphemeralPrivateKey_notPersistedAfterBootstrap`; `DoubleRatchetSessionTest` —
`decrypt_lateMessageOnSupersededDhChain_usesSkippedKey`, `decrypt_orphanOnSupersededDhChain_failsWithoutSkippedKey`,
`snapshot_restore_preservesSupersededDhSkippedKeys`.

---

### P2 — Medium (robustness)

#### 8. Ratchet replay at session layer — 🟡 Partially fixed

Router dedup is per `packetId`. An old ratchet frame replayed inside a **new** envelope (new packet ID) is rejected by
ratchet state / AEAD without releasing plaintext.

**Implemented (ratchet layer):** `DoubleRatchetSession` rejects stale `messageNumber` values (already processed, no
matching skipped key) with `CryptoSessionException.Replay` before mutating receive state. This overlaps with gap #9
hardening.

**Deferred:** Router / protection layer still maps decrypt failures to generic `PROTECTION_FAILED`; no separate
session-level seen-counter store beyond ratchet `recvMessageNumber` and `skipped_message_keys`.

#### 9. Decrypt partial state mutation — ✅ Fixed

`DoubleRatchetSession.decrypt` previously advanced DH ratchet state, skip counters, or consumed skipped keys before AEAD
verification. A failure mid-decrypt could corrupt in-memory state; `DefaultCryptoSessionManager` could supersede the
canonical session on inbound generation reset before the first decrypt succeeded.

**Implemented:**

- **Snapshot rollback** — `decrypt` checkpoints `RatchetSessionState`, runs `decryptPlaintext`, and restores on any
  failure.
- **Deferred skipped-key removal** — skipped message keys are removed only after successful `decryptAead`.
- **Early replay guard** — `rejectReplayIfStale` throws `CryptoSessionException.Replay` when
  `messageNumber < recvMessageNumber` with no matching skipped key (no counter advance).
- **Manager transaction ordering** — `handleInboundGenerationReset` runs after successful `decryptRatchet` in
  `decryptFromInboundHandshake`, so a failed bootstrap+decrypt does not supersede the prior canonical row.

Failed decrypt paths in `decryptAndPersist` / the multi-session fallback loop were already non-persisting (load →
decrypt → persist on success only).

**Tests:** `DoubleRatchetSessionTest` — `decrypt_replayAlreadyDecryptedMessage_rejectsWithoutStateMutation`,
`decrypt_tamperedBodyOnSkippedMessage_preservesStateAndRetries`, `decrypt_tamperedBodyInOrder_preservesState`;
`DefaultCryptoSessionManagerTest.inboundGenerationReset_deferredUntilDecryptSucceeds`.

#### 10. Protocol versioning — ⬜ Open

`SESSION_WIRE_VERSION` exists on `SessionWireFrame`, but there is no version for:

- Ratchet AAD format
- Inner control message types
- Algorithm identifiers

**Fix direction:** Add `cryptoProtocolVersion` (or bump `SESSION_WIRE_VERSION`) when changing KDF labels, AAD binding,
or inner plaintext format.

#### 11. Decode bounds — ✅ Fixed

`RatchetCiphertext.decode` and `SessionWireFrame.decode` had no practical upper bounds on `dhPublicKey` size, body size,
or string lengths. Hostile frames could cause large allocations (partially mitigated by Tor `maxPayloadBytes`).

**Implemented:**

- **`CryptoWireLimits`** — compile-time constants in `CryptoSessionTypes.kt` (default `maxSessionWireFrameBytes` = 4
  MiB, aligned with Tor; semantic caps for DH/ephemeral keys in DER form, ratchet body, inner plaintext, string ids,
  OPK/control blocks, skipped-keys blob).
- **Decode enforcement** — `ByteReader.readByteArray(maxSize)` validates length before allocation; `SessionWireFrame`,
  `RatchetCiphertext`, `RatchetInnerPlaintext`, `InnerSessionControl`, and `RatchetSkippedKeysCodec` apply
  field-appropriate limits.
- **Outbound checks** — `DefaultCryptoSessionManager.encryptMessage` rejects oversized inner plaintext;
  `SignedAndEncryptedMessageProtection` rejects oversized signed payload before decode; encoders validate component
  sizes before building wire bytes.

No runtime config threading — limits are protocol constants at the codec layer.

**Tests:** `CryptoWireLimitsTest` — oversized session wire blob, DH key length, ratchet body length; round-trip sanity.

#### 12. Identity / session reset — ✅ Closed (by design)

**Original concern:** Re-provisioning a peer (new identity keys) might leave stale `crypto_sessions` rows keyed by the
same `peer_device_id`.

**Policy (not a protocol gap):** Identity keys do not change on an existing device. New signing keys imply a *
*new `device_id`**; old sessions for the retired id are unused and pruned by `DefaultCryptoHousekeeping` / explicit wipe
on ban. In-place replacement of identity keys for the same `device_id` is unsupported.

**Already implemented for crypto-session lifecycle (not identity):** `sessionGeneration` bump on idle supersede /
inbound peer reset.

**Ban follow-up — ✅ done:** the router rejects inbound envelopes from a banned `source`, and `CryptoMaintenance`
deletes the `crypto_sessions` of every peer whose device is `BANNED` on its next tick
([Bans and keys](#bans-and-keys)).

---

## Key lifecycle (design, 2026-12-01)

Design of record for signed-prekey (SPK) rotation and one-time prekeys (OPKs). Not built yet; the plan is
[`e2ee-key-lifecycle-plan.md`](e2ee-key-lifecycle-plan.md). Device identity keys stay immutable (they *are* the
identity); only prekeys rotate.

### What each key protects

A session's **first flight** — everything the initiator sends before the responder's first reply — rests on the
X3DH secret alone. With store-and-forward that can be many messages. Once the responder replies, the Double Ratchet
mixes fresh ephemeral DH in on every round trip, and long-term keys no longer matter for what follows.

| Key           | Lifetime                  | Protects                                                                                      |
|---------------|---------------------------|-----------------------------------------------------------------------------------------------|
| IK (device)   | the device's whole life   | Authentication of every handshake                                                             |
| SPK           | one rotation period       | 3-DH first flights: whoever later steals IK + SPK reads every captured first flight under it |
| OPK           | one handshake             | 4-DH first flights: a later theft of IK + SPK is not enough, the OPK private half is gone     |
| Ratchet DH    | one round trip            | Everything after the first reply                                                              |

So rotation is about **forward secrecy of first flights**: delete the old SPK's private half, and captured first
flights under it can no longer be opened by a future thief. The trigger is time, not any event.

### Bans and keys

Sprint 5b planned "ban → key rotation" for Megolm-style sender keys, where a removed member holds a shared group key.
YapYap encrypts per device pair instead, so a banned device holds nothing that opens anyone else's future traffic:
every session it has ends at itself, and each sender stops encrypting to it once that sender's fold commits the ban.
Rotating anyone's SPK changes nothing (the banned device only knew public halves). The exposure window after a ban is
bounded by **ban propagation**, not by key rotation.

What a ban does on the crypto side: every device forgets the banned peer — its `crypto_sessions`, the OPK reserved for
it, and any OPK it reserved for us (crypto maintenance sweeps peers whose device row is `BANNED`; the session part is
built, the OPK part lands with the reserved-OPK phase). The router already
drops inbound envelopes from banned sources and fan-out already excludes them.

### SPK rotation

**Distribution — a global event, `SetSignedPreKey(publicKey, signature)`**, authored by the device whose SPK it is.

- The SPK id is not carried: it derives from the public key (`SPK_ID_PREFIX` + truncated SHA-256), and events carry
  only what cannot be derived.
- `signature` is the device signing key over the public key, the same binding `AddDevice`'s SPK trio uses, so
  `PeerKeys.resolvePeerPreKeyBundle` verifies every SPK the same way whatever its source.
- **Fold rule:** valid iff the author device is the subject (no target field — the author *is* the target), is
  `ACTIVE` at the event's position and not cut off by a revocation seal, and the signature verifies. Anything else is
  ignored like an invalid add. A device's current SPK is its last valid `SetSignedPreKey` in canonical order, else the
  SPK from its `AddDevice`. This replaces the projector's first-write-wins seeding.
- `signed_prekeys` keeps its single writer for chain-derived rows (the global fold); the rotating device's own
  unpublished row is written by `LocalIdentityStore`, as at setup.
- Cost: about 60 devices on a 30-day cycle is ~700 small events a year.
- **Rejected:** carrying SPKs in pings (does not reach an initiator whose peer is offline, and makes the router carry
  identity data) and in-band over sessions (reaches only peers that already have a session — the ones that need the
  SPK least).

**Local lifecycle** — `signed_prekeys.status` replaces `is_active` (and `devices.current_signed_prekey_id`):

| State      | Entered when                                                                                         | Private half |
|------------|------------------------------------------------------------------------------------------------------|--------------|
| `PENDING`  | Maintenance finds the `ACTIVE` SPK older than `signedPreKeyRotation` (activated-at, not created-at)  | keyring      |
| —          | The device appends `SetSignedPreKey` (a leftover unpublished `PENDING` row is published on restart)  | keyring      |
| `ACTIVE`   | The fold commits the event — this device's view, like everyone else's, is the chain's                | keyring      |
| `RETIRED`  | Its successor becomes `ACTIVE`; `retired_at` is set then, so the grace period starts on the chain    | keyring      |
| deleted    | `retiredSignedPreKeyRetention` after `retired_at`: keyring entry, then row                            | gone         |

Peer rows have no grace period: when the fold moves a peer to a new SPK, the old peer row is deleted (nothing pins an
old peer SPK once epoch 2 is gone). Intro and invite payloads carry the `ACTIVE` SPK, never a `PENDING` one.

**Using it:**

- **Initiator — reset on a stale SPK.** Whenever the initiator is about to attach the handshake (no reply yet,
  `recvMessageNumber == 0`), it compares the session's `handshakeSpkId` with the peer's current SPK. If they differ it
  supersedes the session and bootstraps a new generation on the current SPK. Once the peer has replied the session no
  longer depends on the SPK, and nothing changes. This is what keeps a peer that has rotated from leaving an initiator
  stuck sending handshakes it can no longer open; inbound generation reset already handles the responder side.
- **Responder — unknown SPK id is dead bytes.** A handshake naming an SPK we do not hold (retired and deleted, or never
  ours) throws `CryptoSessionException.UnknownSignedPreKey`, mapped to a `PERMANENT` verdict. Today it surfaces as
  `CryptoException.MissingKey` → `IdentityNotReady` → silent `DEFER`, retried until expiry for nothing. The sender's
  NACK drops the outbox row; the pull path re-delivers once the sender has synced the new SPK and reset.
- A responder session that has not sent yet still holds the SPK private half as its ratchet's local DH key. That copy
  lives in `crypto_sessions`, bounded by idle supersede plus `supersededSessionRetention` — accepted.

**Config and invariants** (`CryptoSessionConfig`, local mechanics):

- `signedPreKeyRotation` (default 30 days) and `retiredSignedPreKeyRetention` (default 7 days).
- Checked in `wiring/ConfigInvariants`: `retiredSignedPreKeyRetention` > `binaryEnvelopeLifetime` and >
  `fileTransferTtl`, so a first flight or file OFFER created by an online peer before it folded the rotation always
  opens. Peers offline for longer fall back to the pull path — latency, never loss.

### One-time prekeys: reserved for the next session

#### Why the epoch-2 upgrade goes

The current OPK mechanics are sound (binding to the handshake, canonical-only acceptance, re-offer for out-of-order
delivery, `PENDING` until confirmed, fail-soft), but the OPK lands too late: it is offered over epoch 1 *after* the
responder has replied, when the ratchet has already done what an OPK is for. The epoch-2 4-DH re-handshake secures a
session that is already secure, while the first flight it should have protected went out under 3-DH. Together with the
review findings (backlog item 5) and the extra session lane it
needs, it is removed — and its OPK is moved to where it counts.

#### Design

**Use the offered OPK for the next session's first flight**, not to upgrade the current one.

- **Responder (Bob):** keeps exactly **one OPK reserved per peer device** he has a session with —
  `one_time_prekeys.reserved_for` + status `RESERVED`, unique per peer. Reserving per device is what a prekey
  server provides in Signal: only that device can ever use the key, so two initiators can never race for it.
  - He reserves lazily (first encrypt to a peer with none reserved) and attaches it as an `OpkOffer` to every outbound
    message to that peer (≈ 100 bytes) until it is used.
  - **No time-based prune.** The count is bounded by the network (one per peer device), not by time. A reservation
    ends only when used or when its peer is banned.
  - **Atomic use:** marking it `CONSUMED` and saving the bootstrapped session are one transaction; the keyring entry is
    deleted right after, then the row. A crash in between leaves a `CONSUMED` row that maintenance finishes.
  - After use he reserves a fresh key, so the offers on the new session carry the next one.
- **Initiator (Alice):** keeps the latest offer per peer in a crypto-owned table, `peer_one_time_prekeys` (one row per
  peer device), outside the session rows so it survives session pruning. Nothing else happens on receipt — no
  `PENDING` session, no promotion.
  - The next time she must bootstrap a session to Bob (first contact excepted: idle supersede, generation reset, stale
    SPK reset, tie-break), she runs **4-DH** with Bob's current SPK and the reserved OPK, in the first flight, and
    deletes her stored offer.
  - First contact between two devices stays 3-DH (the conscious [3-DH first](#3-dh-first-4-dh-later) choice). The
    onboarding intro, already AEAD-protected point to point, may later carry one OPK reserved for the sponsor.
- **Offer shape:** `OpkOffer(opkId, opkPublicKey)`. It arrives inside a ratchet message only Bob can produce for Alice,
  so the session binding is dropped; Alice checks that `opkId` derives from `opkPublicKey` and ignores the offer
  otherwise.
- **One session lane per peer.** With the upgrade gone, `sessionEpoch` leaves the wire (`SessionWireFrame`,
  `X3dhWireInfo`) and the schema; each generation records its `X3dhMode`. Gone with it: `SessionStatus.PENDING`,
  promotion, cross-epoch supersede, `pendingEpoch2Retention`, `offeredOpkRetention`, `SessionUpgradePolicy`,
  `OpkOfferBinding`, the epoch-2 SPK pin.

#### Failure handling

| Case                                                                        | Behavior                                                                                                                                       |
|-----------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------|
| Duplicate first flight (direct + relay)                                     | The second copy finds the existing session; the OPK is not touched again.                                                                     |
| Simultaneous bootstrap; tie-break discards Alice's 4-DH session             | If Bob never consumed the key he keeps offering it and Alice stores it again; if he consumed it into the losing session he reserves a new one. |
| 4-DH handshake names an OPK Bob does not hold, or one reserved for another device | `CryptoSessionException.UnknownOneTimePreKey` → `PERMANENT`.                                                                            |
| Alice's 4-DH session (key X) is unreplied and an offer for a different key Y arrives | Bob does not hold X (reservations change only on use): Alice supersedes the session and bootstraps a new generation with Y. Keeps data loss on Bob's side from leaving Alice stuck. |
| Peer banned                                                                 | Its reservation and its stored offer are deleted with its sessions.                                                                            |
| Peer rotated its SPK                                                        | 4-DH always uses the current SPK; the stale-SPK reset above applies unchanged.                                                                 |

---

## Session-retention window for file transfers — ✅ Implemented

The file-transfer path seals each transfer OFFER's private half through the Double Ratchet, and relays replay it
verbatim for up to `fileTransferTtl` (2 days). `supersededSessionRetention` (3 days) keeps superseded generations
decryptable past that, and `wiring/ConfigInvariants` enforces `binaryEnvelopeLifetime < supersededSessionRetention`
and `fileTransferTtl < supersededSessionRetention`.

---

## Wire format summary

### `SessionWireFrame` (magic `YSW1`, version `1`)

| Field               | Notes                                                    |
|---------------------|----------------------------------------------------------|
| `sessionEpoch`      | `1` or `2`                                               |
| `sessionGeneration` | Monotonic per epoch; distinguishes successive bootstraps |
| `outerHandshake`    | Optional; present on initiator sends until peer replies  |
| `ratchet`           | `RatchetCiphertext`                                      |

### `X3dhWireInfo` (inside `outerHandshake`)

| Field                | Encrypted?                  |
|----------------------|-----------------------------|
| `ephemeralPublicKey` | No (required for X3DH)      |
| `signedPreKeyId`     | No                          |
| `sessionEpoch`       | No                          |
| `sessionGeneration`  | No                          |
| `mode`               | No (`THREE_DH` / `FOUR_DH`) |
| `oneTimePreKeyId`    | No (epoch 2 only)           |

### `RatchetCiphertext`

| Field                 | Encrypted?              | AAD?                        |
|-----------------------|-------------------------|-----------------------------|
| `dhPublicKey`         | No                      | Yes (authenticated via AAD) |
| `messageNumber`       | No                      | Yes                         |
| `previousChainLength` | No                      | Yes                         |
| `body`                | Yes (ChaCha20-Poly1305) | —                           |

### Inner plaintext (`RatchetInnerPlaintext`)

| Kind          | Purpose                                                                                            |
|---------------|----------------------------------------------------------------------------------------------------|
| `Payload`     | Application bytes                                                                                  |
| `WithControl` | Application bytes + optional `InnerSessionControl`                                                 |
| `OpkOffer`    | `sessionEpoch`, `sessionGeneration`, `opkId`, `opkPublicKey`, `sessionBinding` for epoch-2 upgrade |

---

## Test coverage

### Unit tests (implemented)

| Test class                         | Coverage                                                                                                                                                                                                                              |
|------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `X3dhHandshakeTest`                | 3-DH / 4-DH shared secret agreement, SPK/OPK ID mismatch rejection                                                                                                                                                                    |
| `DoubleRatchetSessionTest`         | Round-trip, bidirectional, out-of-order, snapshot restore, skip gap limit, header/body tamper rejection                                                                                                                               |
| `DefaultCryptoSessionManagerTest`  | Epoch-1 bootstrap, wire epoch/SPK mismatch rejection, bidirectional, out-of-order, simultaneous init, handshake re-attach, epoch-2 OPK upgrade + binding + re-offer, confirmation supersede, crypto housekeeping, `sessionGeneration` |
| `DefaultOneTimePreKeyStoreJvmTest` | OPK allocate/offer/consume lifecycle, expired-offer prune + key deletion                                                                                                                                                              |
| `KmpCryptoProviderTest`            | AEAD round-trip, AAD round-trip, tamper rejection                                                                                                                                                                                     |

### Integration tests (recommended backlog)

| Scenario                                             | Priority | Status                                                                                                                                                                    |
|------------------------------------------------------|----------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Both peers send first message before any decrypt     | P0       | ✅ `epoch1_simultaneousInit_bothDecryptAndContinue`                                                                                                                        |
| First message lost, second `encryptMessage`          | P0       | ✅ `epoch1_firstMessageLost_secondMessageStillCarriesHandshake`                                                                                                            |
| Message 2 arrives before message 1                   | P0       | ✅ `epoch1_message2ArrivesBeforeMessage1_bobBootstrapFromSecond`                                                                                                           |
| `wire.sessionEpoch != frame.sessionEpoch`            | P0       | ✅ `epoch1_bootstrap_rejectsMismatchedWireSessionEpoch`                                                                                                                    |
| Epoch-2 `signedPreKeyId != epoch-1 handshakeSpkId`   | P0       | ✅ `epoch2_bootstrap_rejectsMismatchedSignedPreKeyId`                                                                                                                      |
| Idle supersede → new generation handshake round-trip | P1       | ✅ `idleSupersede_newGenerationHandshakeRoundTrip`                                                                                                                         |
| Superseded session still decrypts late message       | P1       | ✅ `supersededSession_stillDecryptsLateGen1Message`                                                                                                                        |
| Prune respects retention per generation              | P1       | ✅ `peerMaintenance_pruneRespectsRetention_perGeneration`                                                                                                                  |
| Stale `OpkOffer` from superseded generation ignored  | P1       | ✅ `epoch2_ignoresOfferDecryptedOnSupersededGeneration`                                                                                                                    |
| Invalid `OpkOffer` session binding rejected          | P1       | ✅ `epoch2_rejectsOfferWithInvalidBinding`                                                                                                                                 |
| Same OPK re-offered on subsequent epoch-1 messages   | P1       | ✅ `epoch2_reoffersSameOpkOnSubsequentMessages`                                                                                                                            |
| Epoch-2 send before peer processed OpkOffer          | P1       | ✅ `epoch2_encryptDeferredUntilNextInboundAfterOffer`, `epoch2_earlyEpoch2SendBeforePromote_recoversOnEpoch1`, `epoch2_bootstrapFailsSoft_missingOfferedOpk_staysOnEpoch1` |
| Replay old ratchet frame in new envelope             | P2       | ⬜                                                                                                                                                                         |
| Unused OpkOffer after timeout                        | P1       | ✅ `housekeeping_prunesExpiredOfferedOpkAndClearsSessionMeta`, `DefaultOneTimePreKeyStoreJvmTest`                                                                          |

---

## Security assumptions

1. **Roster trust** — Peer identity encryption keys and SPKs are obtained from a trusted local roster (future: signed
   encrypted DAG). Compromised roster ⇒ MITM until detected. Roster must not in-place replace identity keys for an
   existing `device_id`; new keys ⇒ new device record.
2. **Device revocation** — A compromised device is banned/retired and replaced with a newly provisioned device (
   `device_id` changes). Sessions with the old id are not continued, and peers forget its sessions and OPK
   reservations. A ban triggers no key rotation: with per-device-pair encryption the banned device holds nothing that
   opens other devices' future traffic ([Bans and keys](#bans-and-keys)).
3. **Hop signatures** — Ed25519 on every `BinaryEnvelope`, by the hop that sends it, prevents tampering with the hop
   and routing headers and the content in transit; end to end, the ratchet's AEAD authenticates the content.
4. **SQLCipher** — Session secrets at rest depend on DB encryption and OS keystore for the master key.
5. **Tor / relay observers** — Can see routing metadata and cleartext X3DH wire fields inside the signed payload.
   Message content remains encrypted.
6. **Small network** — Protocol optimized for ~10–20 peers, not hyperscale prekey distribution.

---

## Change log (doc)

| Date       | Notes                                                                                                                                                                              |
|------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 2026-06-26 | Initial E2EE architecture, design choices, gaps, and test matrix documented after Sprint 1 implementation review.                                                                  |
| 2026-06-26 | Marked backlog status: P0.1–P0.2 fixed; P0.3, P1.4, P1.12 partial; session lifecycle + `sessionGeneration` documented.                                                             |
| 2026-06-26 | P0.3 wire epoch mismatch reject test; P1.4 epoch-2 confirmation supersede policy + tests.                                                                                          |
| 2026-06-26 | P1.4 completed: `markEpochSuperseded` refreshes `updatedAt`; retention measured from supersede time.                                                                               |
| 2026-06-26 | P0.3 completed: epoch-2 responder rejects `signedPreKeyId` not pinned to epoch-1 session.                                                                                          |
| 2026-06-27 | P1.5 completed: `OpkStatus` lifecycle, offered-OPK TTL prune via `DefaultCryptoHousekeeping`; bulk pool provisioning deferred.                                                     |
| 2026-06-27 | P1.6 completed: `OpkOffer` session binding, canonical-only upgrade, same-OPK re-offer until epoch-2 confirmed.                                                                     |
| 2026-06-27 | Fail-soft optional OPK upgrade: deferred epoch-2 encrypt (`PENDING` → promote), skip offer on OPK failure, soft epoch-2 bootstrap failure.                                         |
| 2026-06-27 | Housekeeping deletes stale `PENDING` epoch-2 sessions after `pendingEpoch2RetentionSeconds`.                                                                                       |
| 2026-06-27 | P1.7 persistence hardening: initiator ephemeral private keys not persisted; skipped-keys superseded-DH tombstones + session housekeeping bounds exposure. RAM wipe still deferred. |
| 2026-06-28 | P2.9 transactional ratchet decrypt (snapshot rollback, replay guard, deferred generation supersede). P2.8 partially fixed at ratchet layer.                                        |
| 2026-06-28 | P2.11 decode bounds via `CryptoWireLimits` at codec layer.                                                                                                                         |
| 2026-06-28 | Signal-aligned ratchet bootstrap: initiator reuses X3DH ephemeral as first sending DH key; first ratchet header matches `outerHandshake.ephemeralPublicKey`. |
| 2026-11-13 | Documented the planned session-retention window for file transfers (Planned section above; `file/design.md` §4/§15): `supersededRetentionSeconds` → `supersededSessionRetention`, 2 d → 3 d, so ratchet-sealed file OFFERs stay decryptable across `fileTransferTtl`                       |
| 2026-12-01 | Key lifecycle design: SPK rotation via device-authored `SetSignedPreKey` global events with a retired-key grace period; OPKs reserved per peer device for the next session's 4-DH first flight, replacing the epoch-2 upgrade (one session lane per peer); bans forget peer crypto state instead of rotating keys. OPK review findings recorded under backlog item 5; package table updated; session-retention window marked implemented. Plan: `e2ee-key-lifecycle-plan.md`. |
