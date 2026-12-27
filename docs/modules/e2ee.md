# YapYap E2EE Architecture & Security Notes

This document describes the current 1-on-1 end-to-end encryption (E2EE) stack, intentional design choices, implemented
hardening, and known gaps to address before building further protocol features on top.

Related diagrams:

- [`e2ee diagram.mmd`](../history/early-planning/e2ee%20diagram.mmd) — high-level X3DH + Double Ratchet flow
- [`x3dh diagram.mmd`](../history/early-planning/x3dh%20diagram.mmd) — X3DH handshake detail

Primary implementation locations:

| Area                  | Package / type                                                                  |
|-----------------------|---------------------------------------------------------------------------------|
| X3DH                  | `org.yapyap.crypto.e2ee.session.X3dhHandshake`                                  |
| Double Ratchet        | `org.yapyap.crypto.e2ee.session.DoubleRatchetSession`                           |
| Session bootstrap     | `org.yapyap.crypto.e2ee.session.SessionBootstrap`                               |
| Session orchestration | `org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager`                    |
| Simultaneous init     | `org.yapyap.crypto.e2ee.policy.SimultaneousInitPolicy`                          |
| Crypto housekeeping   | `org.yapyap.crypto.e2ee.maintenance.CryptoMaintenance`                          |
| Wire codec            | `org.yapyap.crypto.e2ee.session.CryptoWireCodec` (`SessionWireFrame`, …)        |
| Envelope integration  | `org.yapyap.protection.envelope.RatchetSealer` (and the `Ratchet*Protection`s)  |
| Persistence           | `org.yapyap.crypto.store.DefaultCryptoSessionStore`                             |
| Peer / local keys     | `org.yapyap.crypto.identity.PeerKeys`, `LocalKeys`, `IdentityProvisioning`      |

> **Key lifecycle built (2026-12-02).** The [key lifecycle](#key-lifecycle-design-2026-12-01) section is the
> design of record for signed-prekey rotation and one-time prekeys, and all of it is built: banned peers are
> forgotten, sessions are one lane per peer (the epoch-2 upgrade is gone), SPKs rotate, and OPKs are reserved per
> peer for the next session's 4-DH handshake. Plan and as-built notes:
> [`e2ee-key-lifecycle-plan.md`](../history/e2ee/e2ee-key-lifecycle-plan.md).

---

## End-to-end encryption path

```
Router.sendMessage
  → RatchetMessageProtection.seal (RatchetSealer)
    → DefaultCryptoSessionManager.encryptMessage
      → X3DH bootstrap (no active session: first contact or a new generation)
      → DoubleRatchetSession.encrypt
    → SessionWireFrame.encode → BinaryEnvelope content
  → BinaryEnvelope (MessageHeader: origin, final target) signed by the hop (HopProtection)
  → Tor / WebRTC
```

On receive, the path is reversed: verify the hop signature, decode `SessionWireFrame`, bootstrap session from
`outerHandshake` if needed (with the origin's session), Double Ratchet decrypt, decode inner application bytes. A
frame opened before (`CryptoSessionException.Replay`) is a duplicate — the same content by two routes — and is
ACKed, not refused ([`envelope-redesign.md`](envelope-redesign.md) §3.3). The ratchet recognises one only while it
holds the frame's receive chain; the router knows a later message copy by its content id. A frame that none of the
stored sessions of its generation opens is `SessionCannotOpen`, and `NoSession` means there is no such session; both
defer.

### Layer responsibilities

| Layer               | Protects                                                | Observable on the wire                                |
|---------------------|---------------------------------------------------------|-------------------------------------------------------|
| `BinaryEnvelope`    | Routing, dedup, delivery; hop integrity (Ed25519)       | Hop header, routing header (origin, final target)     |
| `SessionWireFrame`  | Session generation, optional X3DH wire info             | The envelope's content                                |
| `RatchetCiphertext` | Message confidentiality + header integrity (AEAD + AAD) | DH pubkey, counters in ratchet header; body encrypted |

---

## Session model

Each peer device pair has **one session lane**. The first session between two devices starts with a 3-DH X3DH
handshake; every later one is 4-DH, using the one-time prekey the peer
[reserved for us](#one-time-prekeys-reserved-for-the-next-session) (3-DH again only if we hold no offer).

This is **not** a byte-for-byte Signal Protocol implementation. It is a serverless, offline-first adaptation for a small
trusted mesh without a central prekey bundle server.

### Roles

- **Initiator** — sends the first message of a session; attaches `outerHandshake` on each send until the peer has
  replied (`recvMessageNumber == 0` on the initiator session).
- **Responder** — bootstraps from `outerHandshake` on the first inbound message of that session. A `FOUR_DH`
  handshake must name a one-time prekey we still hold reserved for that peer.

### Session generation

A **`sessionGeneration`** counter (per peer and role) distinguishes successive cryptographic sessions with the same
peer (e.g. after idle supersede or a peer reset). Each generation is stored as a separate `crypto_sessions` row so
superseded ratchet state is retained for late decrypt until pruned. At most one row per peer is canonical: the one
outbound messages use.

- A handshake opens a new session when its generation is above our latest RESPONDER generation for that peer; anything
  else decrypts on the stored ones.
- A new initiator session's generation is above **every** generation its device knows of for the pair: its own (a
  per-peer high-water mark in `crypto_session_generations`, which outlives pruned rows) and the peer's. So a
  handshake above our own session was started by a peer that knew ours and gave it up.
- When the peer starts a new session, our older RESPONDER rows are superseded. Whether its session becomes the canonical
  one is decided against our own canonical initiator session
  (`SimultaneousInitPolicy.inboundResponderSessionIsCanonical`):

| Our initiator session | The handshake's generation | Canonical |
|---|---|---|
| any | above ours | theirs |
| unreplied (the two crossed) | below ours | ours; the peer decides the same from its side |
| unreplied (the two crossed) | equal to ours | the session the higher device id started |
| replied | below or equal | ours: the peer is using it, and this is a late first message. Once ours is older than `supersededSessionRetention` no message can be that late, so theirs |

A session that loses is kept superseded, so what was sent on it still opens. (Versions up to 0.4.2-beta counted
generations per role, and let a late first message replace the working session.)

### Recovering a broken session

A ratchet does not repair itself: once two devices disagree about it, every later message in that direction fails.
That happens when more than 256 messages in a row never arrive, when one side no longer has the session (pruned, lost
data), or when a handshake names a key its receiver no longer holds. Whoever **receives** a frame it can't open ends it
(`DefaultCryptoSessionManager.giveUpSession`):

1. It supersedes its own active session, so its next message to the peer starts a new one, ranked above the one that
   failed. The failed frame's generation is not authenticated, so it raises the counter by at most 1000.
2. `CryptoSessionManager.sessionRestarts` names the peer, and the router sends it a `SessionRestartPayload`: an empty
   MESSAGE payload, held by relays like any message, that only carries the handshake. Without it a device that merely
   listens (an incoming call) would never tell the peer.
3. The peer opens the handshake, switches, and sends on the new session from then on. What it had sealed on the old one
   is lost to the ratchet; the pull path fetches those messages again.

It gives up for `NoSession`, `SessionCannotOpen`, `MessageSkipExceeded`, `DecryptionFailed`, `UnknownSignedPreKey`,
`UnknownOneTimePreKey` and a handshake mismatch, but not for a `Replay`, for a `SupersededDhChain` (an old message whose
key is gone; the session is fine) or for an oversized frame. Two limits keep it from doing so needlessly:

- A frame of an **earlier** generation than our current session was most likely sealed before the peer learned of ours
  (relays redeliver such frames for days). It counts only once ours is older than `supersededSessionRetention`.
- Otherwise our current session must be older than `sessionRestartCooldown` (1 minute), so two devices that can't open
  each other's sessions don't restart them in a loop.

No wire change: a peer on an older version switches to the new session as to any other, and refuses the empty payload
only after it has. It does not start a recovery itself, so what only it fails to open stays broken until it is updated;
and one with the higher device id keeps its own session as long as that one is unreplied.

**Fewer lost messages.** A WebRTC signal is sent once and never retried, so each one sealed for an unreachable peer is a
number its ratchet must step over. `WebRtcSignaler` therefore connects first and seals after.

---

## Conscious design choices

These are intentional tradeoffs for YapYap's architecture, not bugs.

### 3-DH first, 4-DH later

Signal prefers 4-DH on first contact when an OPK is available from a bundle server. YapYap has **no server**, so OPKs
are not published in advance. Starting with 3-DH allows:

- encrypted first message to an offline peer via Tor store-and-forward,
- OPKs delivered in-band once the responder is online, used for the **next** session's 4-DH handshake
  ([design](#one-time-prekeys-reserved-for-the-next-session)).

### Cleartext `outerHandshake`

X3DH public material (ephemeral key, signed prekey ID, generation, mode) is sent in `SessionWireFrame.outerHandshake`,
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

**Tests:** `X3dhHandshakeTest.initiatorBootstrap_usesEphemeralAsLocalRatchetKey`,
`DoubleRatchetSessionTest.firstEncrypt_ratchetHeader_matchesX3dhEphemeral`,
`DefaultCryptoSessionManagerTest.firstMessage_aliceToBob_bobDecrypts`.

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

### Session lifecycle (supersede & maintenance)

- **`ACTIVE` / `SUPERSEDED`** — `markSuperseded` is used after the simultaneous-init tie-break, a peer reset (inbound
  `sessionGeneration` bump), a frame of the peer's we could not open
  ([Recovering a broken session](#recovering-a-broken-session)) and idle canonical supersede.
- **Canonical invariant** — at most one canonical row per peer; partial unique index in `Crypto.sq`.
- **`sessionGeneration`** — on wire (`SessionWireFrame` + `X3dhWireInfo`) and in `CryptoSessionMeta`; a new bootstrap
  bumps the generation instead of overwriting superseded rows.
- **Retention** — superseded rows are kept for `supersededSessionRetention` from supersede time (`updatedAt` is
  refreshed on `markSuperseded`), then deleted; idle canonical rows are superseded after `canonicalIdleSupersede`.
- **Banned peers** — `CryptoMaintenance` deletes every session of a peer whose device is `BANNED`.

**Tests:** `DefaultCryptoSessionManagerTest` — simultaneous init, handshake re-attach, idle supersede,
`sessionGeneration` round-trip, superseded late decrypt, per-generation prune; `CryptoMaintenanceTest`.

### Other solid foundations

- X3DH DH term ordering (DH1–DH4) per standard construction
- Signed prekey signature verification in `PeerKeys.resolvePeerPreKeyBundle`
- Double Ratchet with out-of-order support: `skipMessageKeys` refuses a gap above
  `CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP` (256); skipped keys keyed by `(remoteDh, messageNumber)`; a superseded DH
  chain that still has skipped keys is tombstoned via `RatchetSkippedKeyId.SUPERSEDED_DH_CHAIN` in the same
  `crypto_session_skipped_keys` table (no extra DB columns)
- Skipped keys bounded per session: keys and tombstones together stay within `CryptoWireLimits.MAX_SKIPPED_KEYS_COUNT`
  (513: two full skips and a tombstone, the most one message adds). Beyond it the oldest are dropped, in the order they
  were added, which the store keeps. A late message whose key was dropped cannot be opened; on the chain still being
  received it is reported as a `Replay`, since nothing records that its key was dropped rather than used
- Session state persistence (`crypto_sessions` table)
- Per-peer mutex in `DefaultCryptoSessionManager`
- Envelope-level Ed25519 signing over the encrypted payload
- Transactional ratchet decrypt — snapshot rollback on failure, deferred skipped-key removal, stale-`messageNumber`
  replay guard; inbound generation reset deferred until first decrypt succeeds
- Wire decode bounds — `CryptoWireLimits` constants enforced in `ByteReader`/`ByteWriter` (max-size length-prefixed
  fields), session wire / ratchet / inner plaintext decoders, skipped-keys persistence codec; outbound checks at encrypt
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
sessions. When each later receives the other's first message, `bootstrapFromFrame` is skipped (session already
exists) but the local session has the **wrong role**. Decrypt fails.

**Common scenario:** Both users message each other while offline; both queues deliver "first messages" with
`outerHandshake`.

**Implemented:** The higher generation wins, and between equal ones a lexicographic device-id tie-break — lower ID becomes canonical **responder**; higher ID keeps canonical
**initiator**. Rogue duplicate rows marked `SUPERSEDED` when `supersedeRogueSessionsAfterSimultaneousInit` is enabled (
`CryptoSessionConfig`).

**Test:** `DefaultCryptoSessionManagerTest.simultaneousInit_bothDecryptAndContinue`.

#### 2. Handshake only attached when `sendMessageNumber == 0` — ✅ Fixed

**Problem:** `shouldAttachOutboundWire` returned true only when the initiator's `sendMessageNumber == 0`. After the
first `encryptMessage` call:

- A **new** outbound message (new packet) does not include `outerHandshake`.
- If the first message was lost and the app sends again, the peer cannot bootstrap.
- If message 2 arrives before message 1, the peer cannot bootstrap.

**Note:** Outbox **retry of the same envelope** is safe — the payload is frozen at enqueue time and still contains the
handshake.

**Implemented:** `shouldAttachOutboundWire` attaches `outerHandshake` while the initiator has **`recvMessageNumber == 0`
** (peer has not yet replied on that session).

**Tests:** `firstMessageLost_secondMessageStillCarriesHandshake`,
`message2ArrivesBeforeMessage1_bobBootstrapFromSecond`, `stopsAttachingHandshake_afterPeerReply`.

#### 3. Wire metadata validation — ✅ Fixed

**Implemented:**

- `frame.sessionGeneration == wire.sessionGeneration` — validated in `bootstrapFromFrame`.
- `wire.mode` — `X3dhHandshake.responderCompute*` re-check the mode; a `FOUR_DH` handshake must name a one-time
  prekey reserved for its sender (`UnknownOneTimePreKey` → `PERMANENT` otherwise).

The session epoch and the epoch-2 SPK pin went with the one-lane model (key lifecycle phase 2).

**SPK rotation (✅ phase 3):** a handshake naming a signed prekey of ours that is gone fails with
`UnknownSignedPreKey` (`PERMANENT`); an initiator whose unreplied handshake names a prekey the peer has rotated away
from starts a new generation ([SPK rotation](#spk-rotation)).

---

### P1 — High (protocol lifecycle)

#### 4. Dual-epoch overlap — removed

The epoch-2 lane and everything that managed its overlap with epoch 1 (`PENDING` rows, promotion, cross-epoch
supersede, `latestEncryptEpoch`) were removed in key lifecycle phase 2: sessions are one lane per peer.

#### 5. OPK pool lifecycle — removed (redesign pending)

The epoch-2 OPK pool (`one_time_prekeys` with `ALLOCATED` → `OFFERED` → `CONSUMED`, the offer TTL prune) and the
`OpkOffer` session binding were removed in key lifecycle phase 2. They never ran in production (the upgrade policy was
`NEVER`). OPKs come back reserved per peer device for the next session's 4-DH handshake
([design](#one-time-prekeys-reserved-for-the-next-session)).

Review findings that motivated the redesign (2026-12-01):

- `consume` marked a key `CONSUMED` but never deleted its private half from the keyring; the prune only removed
  `OFFERED` rows, so `CONSUMED` (and stranded `ALLOCATED`) keys stayed forever — the key was not one-time.
- A re-offer reused the OPK without refreshing `offered_at`, so the key was pruned two days after its *first* offer
  even while still being offered. An initiator that read a late offer built a `PENDING` epoch-2 session, promoted it,
  and sent 4-DH frames the responder could no longer open (silent `DEFER`); it never fell back, and the pull path
  re-encrypted into the same session: the initiator → responder direction was stuck.
- `consume` committed before the session was persisted; a crash in between burned the OPK into the same stuck state.
- The OPK arrived only after the responder's first reply, when the ratchet had already done what an OPK is for.

#### 7. Sensitive key material in persistence — 🟡 Partially fixed (persistence); RAM wipe deferred

`crypto_sessions` stores:

- `initiator_ephemeral_private_key` — **not written** in session meta after X3DH bootstrap; external ephemeral buffers
  are zeroed once copied into ratchet `local_dh_private_key` (which holds `EK_A` until the first peer reply advances the
  ratchet). Public ephemeral is retained in meta for handshake re-attach and `OpkOffer` binding.
- `crypto_session_skipped_keys` — bounded: at most 256 keys per skip and 513 entries per session, oldest dropped first;
  idle session supersede + retention prune drops whole rows when unused.
- Full ratchet chain state (still at rest under SQLCipher; RAM wipe tracked separately below).

SQLCipher protects at rest. Persistence hardening:

- ~~Zeroing ephemeral private keys after epoch-2 bootstrap completes.~~ ✅ Initiator ephemeral private keys zeroed in RAM
  and omitted from persistence after 3-DH / 4-DH bootstrap.
- ~~Bounding persisted `skipped_message_keys` size.~~ ✅ Total bounded by dropping the oldest entries; superseded receive
  DH chains tombstoned in the existing skipped-keys map while they have skipped keys; late decrypt on old chains; orphan
  superseded headers fail closed; session rows pruned by housekeeping when idle/superseded.
- RAM wipe behavior (Sprint 7 goal) — ⬜ deferred.

**Tests:** `initiatorEphemeralPrivateKey_notPersistedAfterBootstrap`; `DoubleRatchetSessionTest` —
`decrypt_lateMessageOnSupersededDhChain_usesSkippedKey`, `decrypt_orphanOnSupersededDhChain_failsWithoutSkippedKey`,
`snapshot_restore_preservesSupersededDhSkippedKeys`; `SkippedMessageKeysPersistenceJvmTest`.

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

Design of record for signed-prekey (SPK) rotation and one-time prekeys (OPKs), built in four phases
([`e2ee-key-lifecycle-plan.md`](../history/e2ee/e2ee-key-lifecycle-plan.md)). Device identity keys stay immutable (they *are* the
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
it, and any OPK it reserved for us (crypto maintenance sweeps peers whose device row is `BANNED`). The router already
drops inbound envelopes from banned sources and fan-out already excludes them.

### SPK rotation

✅ Built (key lifecycle phase 3): `SetSignedPreKey` (`protocol`), the fold and projector rules, `SignedPreKeyStatus`
on `signed_prekeys`, `DefaultSignedPreKeyRotation` + `SignedPreKeyPublisher` on the maintenance tick, the
initiator's stale-SPK reset and `UnknownSignedPreKey` → `PERMANENT`.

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

✅ Built (key lifecycle phase 4): `OneTimePreKeyStore` / `PeerOneTimePreKeyStore` (crypto/store), the
`WithOpkOffer` inner plaintext, 4-DH bootstrap on both sides, consumption in the session's own transaction, the
stale-offer reset. As built, the reservation's public half is read from the database on every encrypt (the keyring is
touched only to reserve and to bootstrap); a reservation whose keyring half is confirmed absent is dropped so a fresh
one is offered, while a keyring that cannot answer defers the handshake; and a consumed key's row is deleted only once
its keyring entry is confirmed gone, so a failed delete is retried (the row is the only record of the slot).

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
  `PENDING` session, no promotion. An unchanged offer costs one lookup; a used offer stays recorded (`taken`), and an
  offer any of her stored initiator sessions already used is ignored, so copies still in flight or delivered late
  never bring a consumed key back.
  - The next time she must bootstrap a session to Bob (first contact excepted: idle supersede, generation reset, stale
    SPK reset, tie-break), she runs **4-DH** with Bob's current SPK and the reserved OPK, in the first flight, and
    deletes her stored offer.
  - First contact between two devices stays 3-DH (the conscious [3-DH first](#3-dh-first-4-dh-later) choice). The
    onboarding intro, already AEAD-protected point to point, may later carry one OPK reserved for the sponsor.
- **Offer shape:** `OpkOffer(opkId, opkPublicKey)`. It arrives inside a ratchet message only Bob can produce for Alice,
  so the session binding is dropped; Alice checks that `opkId` derives from `opkPublicKey` and ignores the offer
  otherwise.
- **One session lane per peer** (✅ built, phase 2). With the upgrade gone, `sessionEpoch` leaves the wire (`SessionWireFrame`,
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

### `SessionWireFrame` (magic `YSW1`, version `2`)

| Field               | Notes                                                             |
|---------------------|-------------------------------------------------------------------|
| `sessionGeneration` | Monotonic per peer pair; ranks successive bootstraps               |
| `outerHandshake`    | Optional; present on initiator sends until peer replies           |
| `ratchet`           | `RatchetCiphertext`                                               |

### `X3dhWireInfo` (inside `outerHandshake`)

| Field                | Encrypted?                                                  |
|----------------------|-------------------------------------------------------------|
| `ephemeralPublicKey` | No (required for X3DH)                                      |
| `signedPreKeyId`     | No                                                          |
| `sessionGeneration`  | No                                                          |
| `mode`               | No (`THREE_DH` first contact; `FOUR_DH` after)              |
| `oneTimePreKeyId`    | No (`FOUR_DH` only)                                         |

### `RatchetCiphertext`

| Field                 | Encrypted?              | AAD?                        |
|-----------------------|-------------------------|-----------------------------|
| `dhPublicKey`         | No                      | Yes (authenticated via AAD) |
| `messageNumber`       | No                      | Yes                         |
| `previousChainLength` | No                      | Yes                         |
| `body`                | Yes (ChaCha20-Poly1305) | —                           |

### Inner plaintext (`RatchetInnerPlaintext`)

| Kind           | Purpose                                                                                          |
|----------------|--------------------------------------------------------------------------------------------------|
| `Payload`      | Application bytes                                                                                |
| `WithOpkOffer` | Application bytes + the sender's OPK reserved for us (`opkId`, `opkPublicKey`); sent on every message |

---

## Test coverage

### Unit tests (implemented)

| Test class                        | Coverage                                                                                                                                                                       |
|-----------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `X3dhHandshakeTest`               | 3-DH / 4-DH shared secret agreement, SPK/OPK ID mismatch rejection                                                                                                             |
| `DoubleRatchetSessionTest`        | Round-trip, bidirectional, out-of-order, snapshot restore, skip gap limit, header/body tamper rejection                                                                         |
| `DefaultCryptoSessionManagerTest` | Bootstrap, `FOUR_DH` rejection, bidirectional, out-of-order, simultaneous init, handshake re-attach, generation reset, idle supersede, retention prune, `sessionGeneration`    |
| `CryptoSessionRecoveryTest`       | Every way a session breaks repairs both ways round: too many lost messages, a lost first flight, missing sessions, an unknown prekey, both giving up at once; no needless or looping restarts; late first messages; random histories |
| `CryptoMaintenanceTest`           | Banned peers' sessions deleted, active peers' kept                                                                                                                             |
| `DefaultCryptoSessionStoreJvmTest`| SQL store round trip, canonical invariant, `latestGeneration`, `deletePeer`                                                                                                     |
| `SkippedMessageKeysPersistenceJvmTest` | Skipped keys over the SQL store: losses across chains, a largest skip, a long loss-free conversation, oldest dropped beyond the total                                      |
| `KmpCryptoProviderTest`           | AEAD round-trip, AAD round-trip, tamper rejection                                                                                                                              |

### Integration tests (recommended backlog)

| Scenario                                             | Priority | Status                                                     |
|------------------------------------------------------|----------|------------------------------------------------------------|
| Both peers send first message before any decrypt     | P0       | ✅ `simultaneousInit_bothDecryptAndContinue`                |
| First message lost, second `encryptMessage`          | P0       | ✅ `firstMessageLost_secondMessageStillCarriesHandshake`    |
| Message 2 arrives before message 1                   | P0       | ✅ `message2ArrivesBeforeMessage1_bobBootstrapFromSecond`   |
| `FOUR_DH` handshake before reserved OPKs exist       | P0       | ✅ `bootstrap_fourDhHandshake_rejectedWithHandshakeMismatch` |
| Idle supersede → new generation handshake round-trip | P1       | ✅ `idleSupersede_newGenerationHandshakeRoundTrip`          |
| Superseded session still decrypts late message       | P1       | ✅ `supersededSession_stillDecryptsLateGen1Message`         |
| Prune respects retention per generation              | P1       | ✅ `peerMaintenance_pruneRespectsRetention_perGeneration`   |
| Replay old ratchet frame in new envelope             | P2       | ⬜                                                          |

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
| 2026-12-01 | Key lifecycle phases 1–2 built: banned peers' sessions deleted by crypto maintenance; one session lane per peer (epoch-2 upgrade, `sessionEpoch`, the OPK pool and `OpkOfferBinding` removed; wire version 2). Session model, lifecycle, backlog 3–5, wire format and test tables rewritten. |
| 2026-12-02 | Key lifecycle phases 3–4 built: SPK rotation (`SetSignedPreKey`, `SignedPreKeyStatus`, rotation + publisher, stale-SPK reset, `UnknownSignedPreKey`); OPKs reserved per peer for the next session's 4-DH handshake (`WithOpkOffer`, two crypto stores, atomic consumption, stale-offer reset, `UnknownOneTimePreKey`). |
| 2026-12-21 | Skipped keys bounded per session by dropping the oldest, instead of failing the save (which broke a session after 256 turns or losses spread over chains); a chain without skipped keys leaves no tombstone. |
| 2026-12-27 | Broken sessions recover: a device that can't open a peer's frame starts a new session and tells the peer (`sessionRestarts`, `SessionRestartPayload`). Generations rank the sessions of both sides, so a late first message no longer replaces a working session. Call signals are sealed only once connected. `SessionCannotOpen` says why each session failed. |
