# Plan F — forward compatibility

Design: [`spaces.md`](../../modules/spaces/spaces.md) §C.10 (R16–R21). Conventions: [`plan.md`](plan.md).

**Lands first**, before A and B (R21): A adds a global event kind and B adds node types, and both would otherwise
freeze rooms on devices one version behind. F has no dependency on A, B or C.

**End state:**

- A node whose body this device cannot read is never lost and never makes a room freeze for good.
- Content the fold never reads (`Text`, `Call`, `Reaction`) with an unknown body version is `Opaque`, `VERIFIED` and
  chainable.
- Everything the fold may read (event nodes with an unknown kind or body version, `Pin` with an unknown body version,
  unknown node types) is `UNSUPPORTED`: stored, never folded, never chainable, judged again after an upgrade.
- Every event body ends in a `WireExtensions` block, so later fields are tags.

`Reaction` and `Pin` do not exist before B; F states their rule, and B1 applies it when it adds the types.

---

## F1 — Protocol: unknown types, kinds and versions decode (lead review)

Files: `protocol/envelopes/DagPayload.kt`, `GlobalEventPayload.kt`, `RoomEventPayload.kt`, `ProtocolTypes.kt`.

- **Unknown node type:** `DagFrame.read` maps an unknown type byte to a local-only `DagPayloadType.UNSUPPORTED`
  (never written). `DagPayloadType.fromWireValue` itself maps an unknown byte to `UNSUPPORTED`; the frame is its only
  caller. The node decodes to `Opaque`.
- **`Opaque`** generalizes from "a `TEXT` with a newer body": it carries the frame's `payloadType` (possibly
  `UNSUPPORTED`) and the body version, and keeps the received bytes, so the real type byte is never lost. Add
  `val foldRelevant: Boolean` — false for `TEXT`, `CALL` (and `REACTION` once B adds it), true for every other type
  including `UNSUPPORTED` (R16, R17).
- **Unknown body versions:** `GlobalEvent`, `RoomEvent` and `Call` decode to `Opaque` instead of failing, like `Text`
  does today.
- **Unknown event kinds:** `GlobalEventPayload.decode` and `RoomEventPayload.decode` return a new
  `Unknown(kindWire: Byte, bytes: ByteArray)` variant instead of throwing. `Unknown` is never encoded by this device.
  Every exhaustive `when` over the payloads gains its branch (no `else`).
- **Extension blocks (R18):** every event kind's body gains a trailing `WireExtensions` block. An empty block is not
  written; a body that ends where the block would start reads as empty (stored nodes, and devices on the previous
  build keep reading what is written today); a present block holds at least one entry. Unknown tags are kept
  (`unknownExtensions`) and re-encoded, so a later field is a tag, never a position.
- **Room type (R19):** `RoomType.fromWireValue` used by the event codecs maps an unknown value to a local-only
  `RoomType.UNSUPPORTED` (like `UNKNOWN`, never written). `RoomCreated`'s `init` refuses it only for nodes this device
  builds.

**Tests:**

- `DagPayloadFormatTest`: an unknown type byte, and unknown body versions of `GlobalEvent`, `RoomEvent` and `Call`,
  decode to `Opaque` with the right `payloadType` / `foldRelevant`, and re-encode to the received bytes.
- Codec tests: an unknown global and room event kind decodes to `Unknown`; a body with unknown extension tags
  round-trips byte for byte; a stored body without a block decodes.
- `RoomEventPayloadCodecTest`: an unknown room type decodes to `UNSUPPORTED`.

**Verify:** `./gradlew :core:jvmTest --tests '*DagPayload*' --tests '*EventPayload*' --tests '*DecodeBounds*'`

---

## F2 — Verdicts: `UNSUPPORTED` in the engine and the global fold (lead)

Files: `orchestrator/dag/DagTypes.kt`, `DefaultDagEngine.kt`, `fold/global/GlobalFold.kt` and its projector,
`Message.sq`.

- `VerificationState.UNSUPPORTED`. The column is `TEXT`, so no schema change; fix every exhaustive `when`, GUI
  included.
- **Fold relevance is per DAG:** `Opaque.foldRelevant` is false for `TEXT` and `CALL`, true for `GLOBAL_EVENT` only in
  GLOBAL, true for `ROOM_EVENT` only outside GLOBAL, and true for `UNSUPPORTED`. An unreadable event in the other DAG
  is judged like its readable twin: authorship in a room, a wrong-type forgery (`REJECTED`) in GLOBAL.
- **Rooms (the engine writes verdicts):** an unreadable node is judged on its header and signature first.
  `structuralCheck` returns `REJECTED` (final) for the genesis rules and a known kind that fails to decode, and
  `UNSUPPORTED` for a fold-relevant `Opaque` or a `RoomEvent` whose event decodes to `Unknown`. Authorship then decides:
  `INVALID` is `REJECTED`, `UNKNOWN_AUTHOR` is `PENDING`, and only an authentic node is `UNSUPPORTED`. An `Opaque` that
  is not fold-relevant goes through authorship only, as today.
- **GLOBAL (the fold writes verdicts):** the fold input marks `Unknown` events and fold-relevant `Opaque` nodes
  `unsupported`. The fold judges such a node through the reachability and ancestor gate, derivation, author key and
  signature checks first (`REJECTED` poisons descendants, an unresolvable author is `PENDING`), then gives it
  `UNSUPPORTED`: excluded from the fold set, never folded. Only a null event without `unsupported` is a forgery.
- **Chainability:** nothing new — `ancestry_complete` already requires every ancestor `VERIFIED`, so the frontier skips
  `UNSUPPORTED` nodes and their descendants. Confirm no gap row is minted for them (the parent is present).
- **Render:** `UNSUPPORTED` rows never render; fold-irrelevant `Opaque` `CALL` rows do not render either (only `TEXT`
  shows the "newer version" placeholder).
- **Room flag for the GUI:** `RoomDetails.hasNewerContent` (true while the room holds an `UNSUPPORTED` node), read by
  a cheap `EXISTS` query. The room service refreshes it on projector state changes, on an `UNSUPPORTED` ingest and on
  a verdict change from or to `UNSUPPORTED`.

**Tests:**

- Engine: unknown kind → `UNSUPPORTED`; malformed known kind → `REJECTED`; an unreadable node with a bad signature is
  `REJECTED` and with an unknown author `PENDING`; an opaque `GLOBAL_EVENT` in a room is judged by authorship only; a
  child of an `UNSUPPORTED` node is `VERIFIED` but not chainable; no gap row.
- Global fold: an unknown kind is excluded, not rejected; a bad signature is `REJECTED` and poisons descendants; an
  unresolvable author is `PENDING`; an opaque `ROOM_EVENT` in GLOBAL is `REJECTED`. The global dynamics fuzzer plants
  unreadable nodes.
- Render queries hide `UNSUPPORTED` and opaque `CALL` rows (one test per render path, governance standard).

**Verify:** `./gradlew :core:jvmTest --tests '*DagEngine*' --tests '*GlobalFold*' --tests '*Message*Query*'`

---

## F3 — Judging again after an upgrade

Files: `orchestrator/dag/DagEngine.kt`, `DefaultDagEngine.kt`, `orchestrator/store/MessageReprojector.kt`.

- A boot sweep in the engine, `DagEngine.reverifyAllUnsupported()`, re-classifies every `UNSUPPORTED` room row with
  the current decoders (`structuralCheck` + authorship). The room projector's boot runs it before its full re-fold
  of every room. A row that becomes `VERIFIED` releases its descendants through the existing ancestry cascade, and the
  projector re-folds on the verdict change.
- GLOBAL needs nothing: the global fold re-reads every node on each fold.
- The reprojector additionally rewrites `payload_type`, so a node stored as `UNSUPPORTED` gets its real type once
  readable.
- Bump `CURRENT_PROJECTION_VERSION` whenever a decoder is added — already the rule in message-storage.md §4.

**Tests:** a stored `UNSUPPORTED` room event becomes `VERIFIED` after a simulated upgrade (a test decoder registered
for the kind) and its descendants become chainable; a GLOBAL equivalent.

**Verify:** `./gradlew :core:jvmTest --tests '*MessageReprojector*' --tests '*DagEngine*'`

---

## F4 — GUI marker and docs

- GUI: a room with `hasNewerContent` shows "This room has content from a newer version — update to see it" above the
  message list. Rooms of an `UNSUPPORTED` type are hidden from lists with an "update to open" entry. Single-line string
  resources.
- `docs/modules/message-storage.md` §2: replace "unreadable event bodies are rejected with `DECODE_FAILED`" and the `CALL` rule
  with the three outcomes of spaces.md §C.10; §4: the reprojector rewrites `payload_type`; the engine's boot sweep
  re-judges.
- `docs/modules/room events.md` §3 and `docs/modules/global events.md` §4: the `UNSUPPORTED` verdict and that `REJECTED` covers only
  known kinds.
- `docs/guide.md`: the verdict vocabulary.

**Verify:** `./gradlew :core:jvmTest :composeApp:jvmTest`
