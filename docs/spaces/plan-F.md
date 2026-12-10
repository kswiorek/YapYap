# Plan F — forward compatibility

Design: [`spaces.md`](spaces.md) §C.10 (R16–R21). Conventions: [`plan.md`](plan.md).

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
  (never written; `fromWireValue` keeps throwing for every other caller). The node decodes to `Opaque`.
- **`Opaque`** generalizes from "a `TEXT` with a newer body": it carries the frame's `payloadType` (possibly
  `UNSUPPORTED`) and the body version, and keeps the received bytes, so the real type byte is never lost. Add
  `val foldRelevant: Boolean` — false for `TEXT`, `CALL` (and `REACTION` once B adds it), true for every other type
  including `UNSUPPORTED` (R16, R17).
- **Unknown body versions:** `GlobalEvent`, `RoomEvent` and `Call` decode to `Opaque` instead of failing, like `Text`
  does today.
- **Unknown event kinds:** `GlobalEventPayload.decode` and `RoomEventPayload.decode` return a new
  `Unknown(kindWire: Byte, bytes: ByteArray)` variant instead of throwing. `Unknown` is never encoded by this device.
  Every exhaustive `when` over the payloads gains its branch (no `else`).
- **Extension blocks (R18):** every event kind's body gains a trailing `WireExtensions` block. Decode: a body that ends
  before the block reads it as empty (stored nodes); unknown tags are kept and re-encoded. Kinds get the block now even
  with no tags, so later fields never need a position.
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
- **Rooms (the engine writes verdicts):** `structuralCheck` returns `UNSUPPORTED` for an `Opaque` with `foldRelevant`
  and for a `RoomEvent` whose event decodes to `Unknown`. `REJECTED` stays for a known kind that fails to decode, the
  genesis rules and authorship. An `Opaque` that is not fold-relevant goes through authorship only, as today.
- **GLOBAL (the fold writes verdicts):** the fold input treats `Unknown` events and fold-relevant `Opaque` nodes as
  `UNSUPPORTED`: excluded from the fold set like `PENDING`, never `REJECTED`. Only known kinds that fail to decode stay
  proven forgeries.
- **Chainability:** nothing new — `ancestry_complete` already requires every ancestor `VERIFIED`, so the frontier skips
  `UNSUPPORTED` nodes and their descendants. Confirm no gap row is minted for them (the parent is present).
- **Render:** `UNSUPPORTED` rows never render; fold-irrelevant `Opaque` `CALL` rows do not render either (only `TEXT`
  shows the "newer version" placeholder).
- **Room flag for the GUI:** `RoomDetails.hasNewerContent` (true while the room holds an `UNSUPPORTED` node), read by
  a cheap `EXISTS` query.

**Tests:**

- Engine: unknown kind → `UNSUPPORTED`; malformed known kind → `REJECTED`; a child of an `UNSUPPORTED` node is
  `VERIFIED` but not chainable; no gap row.
- Global fold: an unknown kind is excluded, not rejected, and the global dynamics fuzzer still passes.
- Render queries hide `UNSUPPORTED` and opaque `CALL` rows (one test per render path, governance standard).

**Verify:** `./gradlew :core:jvmTest --tests '*DagEngine*' --tests '*GlobalFold*' --tests '*Message*Query*'`

---

## F3 — Judging again after an upgrade

Files: `orchestrator/store/MessageReprojector.kt`, the engine's reverify path, the projectors' boot sweeps.

- The reprojector already re-decodes rows below `CURRENT_PROJECTION_VERSION`. For a row now decodable where it was
  `UNREADABLE`:
    - a room node goes through the engine's classification again (`structuralCheck` + authorship) and gets `VERIFIED` or
      `REJECTED`, through the same path `reverifyPendingFor` uses, so the up-cascade releases its descendants;
    - a GLOBAL node is left to the global fold, whose next commit folds it.
- After the reprojector finishes, the room and global projectors re-fold the rooms whose verdicts changed (their
  existing triggers on verdict changes).
- Bump `CURRENT_PROJECTION_VERSION` whenever a decoder is added — already the rule in message-storage.md §4.

**Tests:** a stored `UNSUPPORTED` room event becomes `VERIFIED` after a simulated upgrade (a test decoder registered
for the kind) and its descendants become chainable; a GLOBAL equivalent.

**Verify:** `./gradlew :core:jvmTest --tests '*MessageReprojector*' --tests '*DagEngine*'`

---

## F4 — GUI marker and docs

- GUI: a room with `hasNewerContent` shows "This room has content from a newer version — update to see it" above the
  message list. Rooms of an `UNSUPPORTED` type are hidden from lists with an "update to open" entry. Single-line string
  resources.
- `docs/message-storage.md` §2: replace "unreadable event bodies are rejected with `DECODE_FAILED`" and the `CALL` rule
  with the three outcomes of spaces.md §C.10; §4: the reprojector re-judges.
- `docs/room events.md` §3 and `docs/global events.md` §4: the `UNSUPPORTED` verdict and that `REJECTED` covers only
  known kinds.
- `docs/guide.md`: the verdict vocabulary.

**Verify:** `./gradlew :core:jvmTest :composeApp:jvmTest`
