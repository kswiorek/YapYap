## Envelope

The wire envelope: one type for every packet family, hop signatures, relay admission. This file derives from
docs/modules/envelope-redesign.md §2, §3 and §6 (the design of record for the envelope layering, agreed 2026-11-24) and
docs/guide.md §2 (protocol service). The old per-family envelope classes and the SIGNED / PLAINTEXT_TEST_ONLY schemes
are gone.

### One BinaryEnvelope for every packet family

One envelope type on the wire, `BinaryEnvelope` v2, for every family (MESSAGE, SIGNAL, SYSTEM, BOOTSTRAP, FILE). Shape:
a signed hop header (one hop: who handed these bytes to whom, now — source and target are always the two ends of this
hop), a public routing header chosen by packetType, opaque end-to-end content, and an Ed25519 hop signature by source.

Source: envelope-redesign.md §2.

### Every hop signs; content is copied verbatim, never re-signed

Every packet is signed by its hop's source; relays sign what they forward. The hop signature covers hop header ‖ routing
header ‖ contentId (the content's hash, so the signing input stays small and the hash is computed once). Content is
copied verbatim end-to-end and never re-signed by its origin's signature; per-family nonce/signature fields are gone
(packetId is in the signed bytes). `RoutingContext.envelope(...)` builds and signs every envelope we send, so no routing
code assembles an unsigned one.

Source: envelope-redesign.md §2, §6, §11.

### contentId = SHA-256 (content), derived, never on the wire

`contentId` is SHA-256 of the content, 32 bytes. It is derived, never put on the wire. It is what the hop signature
covers, what relays key their storage by, and for a file OFFER it is the `sealId`.

Source: envelope-redesign.md §2.

### Expiry is the content's, not the hop's; never extended

The first hop sets `expiresAt`; every later hop copies it and never extends it. For a file transfer it is the seal's
expiry. Content lifetime (`binaryEnvelopeLifetime`, `fileTransferTtl`) must stay below `supersededSessionRetention` so
sealed/ratcheted content stays openable for as long as any copy can arrive.

Source: envelope-redesign.md §2, §6.

### Relay admission: only from the origin; one hop, ever

A packet whose routing header names a final target other than us is relay traffic. It is admitted only when the hop
source is the packet's origin, the origin is a known, non-banned device, and the final target is a known device. Relays
never accept from relays (the one-hop rule closes the message cache-stuffing hole). A forward is a new hop envelope from
the relay: new packetId, relay as source, routing header and content copied, expiresAt copied, signed by the relay. A
forwarding relay never deposits elsewhere.

Source: envelope-redesign.md §3.2, §6.

### A ratchet Replay is a duplicate, not a violation — ACK it

The same content can legitimately reach its target twice (direct + relay copy, two relay copies). A ratchet Replay means
the frame was opened before; protection maps it to `ProtectionException.Duplicate` (reason DUPLICATE, disposition stays
PERMANENT since these bytes can never be opened again) and the inbound processor answers it like a processed packet:
ACK, logged at debug. Nothing is processed twice; a forged duplicate earns an ACK and nothing else. Once the ratchet has
moved on it can't tell a late copy, so message content is also recognised by its `contentId`, kept on the `dedup` row of
the packet that opened it (`PacketDeduplicator.markOpened`/`wasOpened`).

Source: envelope-redesign.md §3.3, §6.

### Observability profiles must be honest labels

Each family's routing header and content get an observability profile (`EnvelopeObservability`) saying which routing
metadata is visible on the wire. Labels must be honest: SYSTEM payloads, only signed, are marked routing-visible, not
PROTECTED.

Source: envelope-redesign.md §2.

### A value on the wire has a reader that acts on it

A field, flag or reason code sent to another device must change what that device does or shows. If the receiver ignores
it, or treats it exactly like a value that already exists and means the same, don't send it. Detail that only explains
a failure stays on the device where it happened, in its log or status screen. Test the difference a new value makes.
A field reserved for later needs the owner's decision and a KDoc that marks it as future-proofing.

Source: owner decision, 2026-12-21; docs/modules/mobile/push-notifications.md D34.

### Pre-fleet schema/wire changes are made plainly (no version negotiation)

While no fleet exists, wire and schema changes are made plainly: no version negotiation, no
decoders for old *envelope* layouts (the envelope v2 change landed as `6.sq`, the whole migration of its
time: schema history, not a current rule). Old nodes failing decode on a new
payload type NACK `DECODE_FAILED` without storing — acceptable pre-fleet; bump nothing, document it.

**Exception: DAG nodes.** Signed history is permanent, so every DAG node layout shipped from format version 1
on stays decodable (a layout change is a new body version with its decoder kept). Only
transient rows (outbox, dedup, file transfers) may be reset by a breaking change. See `docs/modules/message-storage.md` §2.

**Exception: call presence.** `CallPresence.receiving` is sent only to devices that say they read it, so that versions up to
v0.4.2-beta3 stay in calls with newer ones (owner decision, 2026-12-28; kswiorek/YapYap#75 removes it).

Source: envelope-redesign.md intro.
