## E2EE

The end-to-end encryption layer: X3DH, Double Ratchet, session lifecycle, prekey lifecycle. The authoritative source for this file
is docs/modules/e2ee.md, which documents the implemented design (session model, hardening, test coverage) — this is a deliberate
serverless, offline-first adaptation of the Signal design for a small trusted mesh, not a byte-for-byte Signal Protocol
implementation.

### One session lane per peer: 3-DH first contact, 4-DH later

Each peer device pair has exactly one session lane; there are no session epochs and no in-band upgrade. The first
session between two devices is 3-DH (first contact while the responder may be offline; no one-time prekey needed up
front); every later session is 4-DH when the initiator holds an offer — the one-time prekey (OPK) the peer reserved for
it — and 3-DH again only if it holds none. `X3dhMode` is recorded per session generation and on the wire.

Sources: docs (e2ee.md — Session model; Key lifecycle) · confidence 90.
Evidence:

- e2ee.md (Session model): "Each peer device pair has **one session lane**. The first session between two devices
  starts with a 3-DH X3DH handshake; every later one is 4-DH, using the one-time prekey the peer reserved for us (3-DH
  again only if we hold no offer)."
- e2ee.md (Key lifecycle, one session lane per peer): "`sessionEpoch` leaves the wire (`SessionWireFrame`,
  `X3dhWireInfo`) and the schema; each generation records its `X3dhMode`. Gone with it: `SessionStatus.PENDING`,
  promotion, cross-epoch supersede, `pendingEpoch2Retention`, `offeredOpkRetention`, `SessionUpgradePolicy`,
  `OpkOfferBinding`, the epoch-2 SPK pin."
- e2ee.md: "This is **not** a byte-for-byte Signal Protocol implementation. It is a serverless, offline-first adaptation
  for a small trusted mesh without a central prekey bundle server."

### YapYap-specific HKDF labels

X3DH and Double Ratchet use YapYap-specific HKDF `info` strings (`YapYapX3DH`, `YapYapDR_RK`, `YapYapDR_CK`) — not
libsignal-compatible, accepted for an internal protocol.

Sources: docs (e2ee.md — Custom KDF labels) · confidence 87.
Evidence:

- e2ee.md: "X3DH and Double Ratchet use YapYap-specific HKDF `info` strings (`YapYapX3DH`, `YapYapDR_RK`,
  `YapYapDR_CK`). This is not libsignal-compatible but is acceptable for an internal protocol."

### Signal-aligned ratchet bootstrap

After X3DH, the initiator's first ratchet sending key is the X3DH ephemeral (`EK_A`), not a separately generated key;
the responder seeds the ratchet with its signed prekey (`SPK_B`) as local DH material. The first outbound
`RatchetCiphertext.dhPublicKey` therefore matches `outerHandshake.ephemeralPublicKey` (Signal/libsignal convention).

Sources: docs (e2ee.md — Signal-aligned ratchet bootstrap) · confidence 89.
Evidence:

- e2ee.md: "the initiator's **first ratchet sending key** is the X3DH ephemeral (`EK_A`), not a separately generated
  key. The responder seeds the ratchet with its **signed prekey** (`SPK_B`) as local DH material."

### Ratchet header authenticated via AEAD associated data

`RatchetCiphertext` header fields (`dhPublicKey`, `messageNumber`, `previousChainLength`) are authenticated but not
encrypted, bound to the ciphertext body via ChaCha20-Poly1305 AAD using canonical header serialization. Tampering with
any header field causes AEAD verification failure rather than silent corruption; the skipped-message decrypt path also
passes AAD.

Sources: docs (e2ee.md — Ratchet header AAD) · confidence 90.
Evidence:

- e2ee.md: "header fields … are authenticated but not encrypted. They are bound to the ciphertext body via
  ChaCha20-Poly1305 AAD" and "Tampering with any header field causes AEAD verification failure rather than silent
  corruption."

### Canonical session invariant, sessionGeneration and the initiator high-water mark

At most one canonical row per peer, enforced by a partial unique index in `Crypto.sq`. A `sessionGeneration` counter
(per peer and role; on wire via `SessionWireFrame` + `X3dhWireInfo`) distinguishes successive cryptographic sessions
with the same peer; each generation is a separate `crypto_sessions` row — a new bootstrap bumps the generation instead
of overwriting superseded rows. A handshake opens a new session when it is above our latest RESPONDER generation for
that peer. A new initiator session is numbered above every generation we know of for the pair, the peer's included, and
above the per-peer high-water mark in `crypto_session_generations`, so generations rank both sides' sessions and pruning
never hands a number out again. Superseded rows are retained for `supersededSessionRetention` from supersede time (and stay decryptable until
pruned); idle canonical rows are superseded after `canonicalIdleSupersede`. When the peer starts a new session, our
older RESPONDER rows are superseded.

Sources: docs (e2ee.md — Session generation; Session lifecycle) · confidence 91.
Evidence:

- e2ee.md: "**Canonical invariant** — at most one canonical row per peer; partial unique index in `Crypto.sq`."
- e2ee.md: "**`sessionGeneration`** — on wire (`SessionWireFrame` + `X3dhWireInfo`) and in `CryptoSessionMeta`; a new
  bootstrap bumps the generation instead of overwriting superseded rows."
- e2ee.md (Session generation): "A new initiator session's generation is above **every** generation its device knows of
  for the pair".
- e2ee.md: "**Retention** — superseded rows are kept for `supersededSessionRetention` from supersede time …, then
  deleted; idle canonical rows are superseded after `canonicalIdleSupersede`."

### Handshake attaches while the peer has not replied (recvMessageNumber == 0)

The initiator attaches `outerHandshake` on each send until the peer has replied (`recvMessageNumber == 0` on the
initiator session), — so a lost first message or out-of-order delivery still lets the peer bootstrap.

Sources: docs (e2ee.md — P0.2, Fixed) · confidence 90.
Evidence:

- e2ee.md: "`shouldAttachOutboundWire` attaches `outerHandshake` while the initiator has **`recvMessageNumber == 0`**
  (peer has not yet replied on that session)."

### Wire metadata cross-validation at bootstrap

`bootstrapFromFrame` must cross-validate: `frame.sessionGeneration == wire.sessionGeneration`, and the handshake mode
(`X3dhHandshake.responderCompute*` re-check it). A `FOUR_DH` handshake must name a one-time prekey reserved for its
sender, otherwise `UnknownOneTimePreKey` (`PERMANENT`). A handshake naming a signed prekey we no longer hold (retired
and deleted, or never ours) throws `UnknownSignedPreKey` (`PERMANENT`) — never a silent `DEFER` retried until expiry.

Sources: docs (e2ee.md — Wire metadata validation; SPK rotation) · confidence 90.
Evidence:

- e2ee.md (backlog 3): "`frame.sessionGeneration == wire.sessionGeneration` — validated in `bootstrapFromFrame`";
  "a `FOUR_DH` handshake must name a one-time prekey reserved for its sender (`UnknownOneTimePreKey` → `PERMANENT`
  otherwise)."
- e2ee.md (SPK rotation): "A handshake naming an SPK we do not hold … throws `CryptoSessionException.UnknownSignedPreKey`,
  mapped to a `PERMANENT` verdict."

### Signed-prekey rotation is a global event with a status lifecycle

An SPK rotates by a device-authored global event `SetSignedPreKey(publicKey, signature)` (the SPK id derives from the
public key; the signature is the device signing key over it). The fold accepts it only if the author device is ACTIVE at
the event's position and not cut off by a revocation seal and the signature verifies; a device's current SPK is its last
valid `SetSignedPreKey` in canonical order, else the SPK from its `AddDevice`. `signed_prekeys.status` is PENDING →
ACTIVE → RETIRED → deleted, with exactly one ACTIVE per device; ACTIVE is entered only when the fold commits the event,
and `retired_at` starts the grace period (`retiredSignedPreKeyRetention` > `binaryEnvelopeLifetime` and
`fileTransferTtl`, checked in `ConfigInvariants`). Peer rows have no grace period. An initiator whose unreplied
handshake names a stale peer SPK supersedes the session and bootstraps a new generation on the current one.

Sources: docs (e2ee.md — Key lifecycle, SPK rotation; global events.md §7) · confidence 90.
Evidence:

- e2ee.md: "Distribution — a global event, `SetSignedPreKey(publicKey, signature)`, authored by the device whose SPK it
  is"; the fold rule and the state table `PENDING` / `ACTIVE` / `RETIRED` / deleted.
- e2ee.md: "Initiator — reset on a stale SPK … it compares the session's `handshakeSpkId` with the peer's current SPK. If
  they differ it supersedes the session and bootstraps a new generation on the current SPK."
- e2ee.md: "`retiredSignedPreKeyRetention` > `binaryEnvelopeLifetime` and > `fileTransferTtl`".

### One-time prekeys are reserved per peer device for the next session

The responder keeps exactly one OPK reserved per peer device it has a session with (`one_time_prekeys.reserved_for`,
status RESERVED, unique per peer), reserved lazily on first encrypt and attached as an `OpkOffer(opkId, opkPublicKey)`
inside the ratchet plaintext (`WithOpkOffer`) of every outbound message until used. There is no time-based prune; a
reservation ends only when used or when its peer is banned. Use is atomic: marking it CONSUMED and saving the
bootstrapped session are one transaction, the keyring entry is deleted right after, and the row only once the keyring
entry is confirmed gone. The initiator stores the latest offer per peer device in `peer_one_time_prekeys` (outside the
session rows, so it survives session pruning), checks that `opkId` derives from `opkPublicKey`, ignores an offer any of
its stored initiator sessions already used, and runs 4-DH with it on the next bootstrap it must perform (never on first
contact), deleting the stored offer.

Sources: docs (e2ee.md — Key lifecycle, One-time prekeys: reserved for the next session) · confidence 90.
Evidence:

- e2ee.md: "keeps exactly **one OPK reserved per peer device** he has a session with — `one_time_prekeys.reserved_for`
  + status `RESERVED`, unique per peer"; "**No time-based prune.** The count is bounded by the network (one per peer
  device)."
- e2ee.md: "**Atomic use:** marking it `CONSUMED` and saving the bootstrapped session are one transaction."
- e2ee.md: "keeps the latest offer per peer in a crypto-owned table, `peer_one_time_prekeys` (one row per peer device),
  outside the session rows so it survives session pruning"; "Offer shape: `OpkOffer(opkId, opkPublicKey)` … Alice
  checks that `opkId` derives from `opkPublicKey` and ignores the offer otherwise."
- e2ee.md (failure table): an unreplied 4-DH session naming key X when an offer for a different key Y arrives is
  superseded and a new generation bootstraps with Y.

### Simultaneous initiation: the higher generation wins, then the device-id tie-break

When both peers send a first message before either receives the other's, the session of the higher generation wins at
both ends; of equal ones a lexicographic device-id tie-break decides: the lower ID becomes the canonical responder, the
higher ID keeps the canonical initiator; rogue duplicate rows are marked SUPERSEDED. An initiator session of ours the
peer has replied on yields only to a higher generation (the peer gave ours up); a lower or equal one is a late first
message, which is opened and does not replace the working session.

Sources: docs (e2ee.md — P0.1, Fixed) · confidence 89.
Evidence:

- e2ee.md: "Lexicographic device-id tie-break — lower ID becomes canonical **responder**; higher ID keeps canonical
  **initiator**. Rogue duplicate rows marked `SUPERSEDED` when `supersedeRogueSessionsAfterSimultaneousInit` is
  enabled."

### A pair of devices never stays broken: whoever can't open a frame starts a new session

No failure to open a peer's frame may be a dead end. The receiver gives up its own session, starts one ranked above the
failed frame's, and sends the peer a `SessionRestartPayload` so that it learns of it; content already sealed on the old
session comes back over the pull path. A new `CryptoSessionException` must decide in `sessionsDisagree` whether the
peer's later frames fail too. Limits: a frame of an earlier generation counts only once our session is older than
`supersededSessionRetention`, any other once it is older than `sessionRestartCooldown`. The frame is unauthenticated, so
it may raise the generation counter only by a bounded step. Verdicts are unchanged: the packet itself still gets its
silent DEFER or its NACK.

What is sent once and never retried (a WebRTC signal) is sealed only when it can leave: the peer's ratchet steps over at
most `MAX_SKIP_PER_CHAIN_STEP` messages that never arrived.

Sources: owner decision (2026-12-27) · docs (e2ee.md — Recovering a broken session) · tests
(`CryptoSessionRecoveryTest`).

### Transactional ratchet decrypt (no state mutation on failure)

Double Ratchet decrypt must be transactional: snapshot/rollback of ratchet state on any failure; skipped message keys
removed only after successful `decryptAead`; an early replay guard throws `CryptoSessionException.Replay` on stale
`messageNumber` with no matching skipped key before mutating receive state; inbound generation reset runs only after the
first decrypt succeeds (a failed bootstrap+decrypt must not supersede the prior canonical row).

Sources: docs (e2ee.md — P2.9, Fixed) · confidence 90.
Evidence:

- e2ee.md: "**Snapshot rollback** — `decrypt` checkpoints `RatchetSessionState`, runs `decryptPlaintext`, and restores
  on any failure. **Deferred skipped-key removal** — skipped message keys are removed only after successful
  `decryptAead`. **Early replay guard** …"
- e2ee.md: "**Manager transaction ordering** — `handleInboundGenerationReset` runs after successful `decryptRatchet` …
  so a failed bootstrap+decrypt does not supersede the prior canonical row."

### Decode bounds are protocol constants at the codec layer

All wire decoders enforce size bounds via `CryptoWireLimits` compile-time constants (`ByteReader.readByteArray(maxSize)`
validates length before allocation), applied by `SessionWireFrame`, `RatchetCiphertext`, `RatchetInnerPlaintext`,
`InnerSessionControl` and the skipped-keys codec. Outbound checks reject oversized inner plaintext and oversized signed
payload before decode. No runtime config threading — limits are protocol constants at the codec layer.

Sources: docs (e2ee.md — P2.11, Fixed) · confidence 90.
Evidence:

- e2ee.md: "**`CryptoWireLimits`** — compile-time constants in `CryptoSessionTypes.kt` … **Decode enforcement** —
  `ByteReader.readByteArray(maxSize)` validates length before allocation" and "No runtime config threading — limits are
  protocol constants at the codec layer."

### Immutable device identity — no in-place key rotation

`device_id` is derived from the device signing public key (`peerIdFromPublicKey`). Signing and encryption identity keys
are fixed at provision time and never rotated in place on an existing device record. New keys for a user mean a new
device (new `device_id`, new roster entry, fresh X3DH sessions). Compromise is handled by banning/retiring the old
device (sessions for that peer_device_id are pruned or wiped); in-place IK/encryption-key replacement on the same
`device_id` is unsupported — indistinguishable from roster MITM. Only prekeys rotate (SPK rotation above);
`sessionGeneration` bumps handle crypto-session lifecycle only.

Sources: docs (e2ee.md — Immutable device identity; guide.md §7; global events.md §3) · confidence 92.
Evidence:

- e2ee.md: "`device_id` is derived from the device **signing** public key (`peerIdFromPublicKey`). Signing and
  encryption identity keys are fixed at provision time and are **not rotated in place** on an existing device record."
- e2ee.md (policy table): "New keys for a user → **New device** … In-place IK/encryption key replacement on same
  `device_id` → **Unsupported** — indistinguishable from roster MITM without a heavy re-trust flow."
- guide.md §7: "Device identity keys are immutable; there is no identity-key rotation."
- global events.md §3: "Re-adding after removal requires a fresh key set → new device_id → effectively a new device.
  This is what makes removal a ban."

### Cleartext outerHandshake is a conscious design choice

X3DH public material (ephemeral key, signed prekey ID, generation, mode) is sent in `SessionWireFrame.outerHandshake` outside
the ratchet ciphertext and is not confidential — required by X3DH itself. On a direct send the origin's hop signature
covers it; on a relayed one the origin's authorship rests on the handshake and ratchet: a frame decrypts only under keys
derived from the origin's identity key, which a relay never holds, so tampering yields a decrypt failure, never a
forgery.

Sources: docs (e2ee.md — Cleartext `outerHandshake`) · confidence 87.
Evidence:

- e2ee.md: "This matches the fundamental constraint of X3DH: the responder must see DH public keys to derive the shared
  secret. The block is **not confidential** … a frame decrypts only under keys derived from the origin's identity key,
  which a relay never holds."

### Banned peers' crypto state is forgotten, with no key rotation

A ban triggers no key rotation: encryption is per device pair, so a banned device holds nothing that opens other
devices' future traffic, and the exposure window is bounded by ban propagation. On the crypto side, crypto maintenance
deletes the `crypto_sessions` of every peer whose device is `BANNED` on its next tick, together with the OPK reserved
for it and any offer it made to us (`peer_one_time_prekeys`); the router already drops inbound envelopes from banned
sources and fan-out excludes them.

Sources: docs (e2ee.md — Bans and keys; backlog 12) · confidence 90.
Evidence:

- e2ee.md (Bans and keys): "every device forgets the banned peer — its `crypto_sessions`, the OPK reserved for it, and
  any OPK it reserved for us (crypto maintenance sweeps peers whose device row is `BANNED`)."
- e2ee.md: "Rotating anyone's SPK changes nothing (the banned device only knew public halves). The exposure window after
  a ban is bounded by **ban propagation**, not by key rotation."
