# Spaces, account metadata & reactions — backend design sketch

Status: **design converged through four review rounds** (December 2026). Modules A and B
are settled end-to-end; Module C was reworked in the third round onto a one-way correlated
substrate, a shared seal kernel and genesis-less space rooms, and the fourth round settled
the space lifecycle and voluntary joins. Each module's decision record is in-section, and the
shapes the rounds superseded are recorded at the end of Module C so they are not re-derived.
The implementation round (December 2026) settled the remaining code-level choices; they are
corrected in place below and listed in **Decisions (I)** at the end. The implementation plan is
[`plan.md`](plan.md) with one file per module ([`plan-A.md`](plan-A.md),
[`plan-B.md`](plan-B.md), [`plan-C.md`](plan-C.md)); landed behaviour moves into
`../guide.md` / the layer docs per the same-change rule.

Related: [`../guide.md`](../guide.md) (§4 data ownership, §8 not-done list), [
`global events.md`](../global%20events.md),
[`room events.md`](../room%20events.md) (§2 owner slot, §4 sibling folds and the rule of three, §10 open item this
sketch picks up), [`../message-storage.md`](../message-storage.md) (§2 wire layout and the frozen header).

The change set splits into three modules that can be designed and implemented separately:

- **Module A — account metadata on GLOBAL** (username changes, general profile metadata,
  avatars/background images). Touches the global tier plus the file transfer triggers and the
  serve gate. No dependencies.
- **Module B — reactions & pins as DAG nodes.** Touches the message tier (payload types +
  projection + render reads) and, for standalone-room pins, the room fold. No dependency on A;
  the space-room half of its gates lands with C.
- **Module C — spaces & roles.** The large one. Internally split:
    - **C1** — the substrate (DAG header format v2, the v1 decoder kept, space claims and
      judged eras, named room tips on narrowing revocations, genesis-less space rooms, the
      orphan/hold/sync delta), the seal-kernel extraction, the control-room fold, the
      space-room evaluator (access rows, per-message authorization), invites and joins.
    - **C2** — custom roles on top (the role lifecycle events and the editor); the mechanism
      exists from C1, since judging eras at all requires resolving roles.
    - **C3** — GUI (space list, room tree, role editor, member management, join policy UI,
      archived tab).

Suggested landing order: **A → B → C1 → C2 → C3.** A and B are small and independent; C1
carries the substrate — the only change to load-bearing sync machinery — and should land
with only the default role so the correlated evaluation is provable on its own.

---

## Module A — account metadata events on the global room

### Event

`GlobalEventPayload` gains one kind:

| Event                   | Carries                                                                                                               | Notes                                                                                                                                                    |
|-------------------------|-----------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| `UpdateAccountMetadata` | a list of text entries `(key, value)` (bounded on receive, A2) **plus a list of typed resource references** (§ below) | **No target field** — the subject is always the node's `senderAccountId`, so there is nothing to smuggle. Own-account content, like `RemoveDevice(own)`. |

`AddAccount.displayName` stays as the initial value; `UpdateAccountMetadata` overrides it and
any later fields. The text entries carry the plain-text well-known keys (`"name"`, later
pronouns, bio, links…) as a bounded list of `(key, value)` string pairs written by the
hand-written codec — no JSON (I1); resources (avatars, backgrounds, later keys) are **typed
references, not text values** — see the next section. Adding a text field or a resource key later is a GUI +
read-side concern only; only the fixed hot-key set is a protocol decision. Neither touches
the event, fold or wire format again.

### Fold rule

Deterministic and boring on purpose: **the last valid `UpdateAccountMetadata` in canonical
order wins** per account, and it replaces the *whole* metadata state — text entries and
resource list together, so clearing a kind (dropping it from the next event) is the removal
path, no dedicated clear event. (Whole-state replacement is right here because the account is
the only author; spaces and rooms, with several concurrent admin authors, use per-key diffs
instead — §C.3.) Validation is content-shape only (decodable entries, no duplicate keys,
non-blank name within its bound when present, well-formed resource refs); an invalid one is stored `VERIFIED` and
ignored (authenticity-only doctrine — malformed content never forks the chainable graph). Unknown
resource *kinds* are preserved verbatim for re-encode and given no commit effect (the
`unknownExtensions` pattern — a newer writer's kind is invisible to an older fold, never
fatal).
No seals: the event exercises no authority over anything but the author's own profile. A banned
account's backdated metadata event can only change its own name at an old position — harmless,
positional kills cover the post-ban window, and the store-don't-drop column stays monotone.

**The text bound is receive-side, split into what converges and what need not (A2).**
Authoring-side enforcement cannot work in an open-source network — a modified client simply
skips it — so enforcement moves to the receivers, in two tiers:

- **`"name"` is a hard protocol constant** (the thread-name bounds are the precedent), checked
  with the other shape rules: over-long or blank → the event is ignored whole. Uniform,
  deterministic, no config — the one field every roster and member list reads is enforced
  for real.
- **The free-text entries are stored verbatim, projected selectively.** The commit admits
  entries (in wire order, `"name"` first) while they fit the node's budget — the network-uniform config value, 2 KiB
  default — dropping *whole* keys past it, never truncating mid-value. Nothing is dropped
  from the network: the full entry list stays in the stored node and syncs and serves like any
  content, so trimming is a local view, not a deletion — a raised bound re-admits trimmed keys
  on the next re-fold. Which keys survive is the **sender's concern**: it is display-only
  data, so a sender that wants a field to show keeps its document inside the bound (the
  default GUI trims its largest fields first and never drops `"name"`). The hard ceiling for
  a hacked client writing profile essays is the ordinary message frame budget. The budget is
  an `OrchestratorConfig` field exposed as a `FieldSource.NETWORK` setting (I3).

The split keeps convergence where it must be absolute: *which* event wins is a pure function
of the stored set, size-blind and config-blind; *what* each node commits from the free-text
fields is local policy. Divergence is confined to non-critical display data — accepted (A2).

Commit: `accounts.display_name` remains the structured, `NOT NULL`, hot read (roster, member
lists); the budgeted text entries go to a `metadata_entries` table and the resource refs to a
`media_refs` table — both shared with spaces and rooms, keyed by a typed subject (account,
space, room) and a **scope room** (GLOBAL for accounts, the space's control room for spaces
and their rooms) (I2). One row per subject × key. All three are
chain-derived fields on the same fold commit path (local-only columns keep being preserved by
the merge). `IdentityStateChange` gains `AccountMetadataChanged(accountId)` so the GUI can
refresh open profiles; the fold's shadow state carries the defining metadata node per account (like
`signedPreKeyNodeId`), and the projector resolves name, entries and media from it.

### Avatars & background images — the transfer machinery reused

Profile media ride the event as references, never as bytes, and the existing file machinery
does the work — "treat them like normal attachments, but on the global room":

- **Wire shape — a general manifest (A4):** each entry is `ProfileMedia(key, fileId,
  mimeType, totalBytes, pixelSize)` — the `Attachment` field set minus the file name, plus an **arbitrary, bounded key**
  (the list length is bounded by the message frame, I1). Keys work exactly like
  the text entries' keys: `"avatar"` and `"bg"` today; anything a newer writer invents is preserved
  verbatim for re-encode and committed as an **inert reference row** the fold never
  interprets. What is *not* arbitrary is the **fixed hot-key set** (`avatar`, `bg`) — the
  only keys the transfer processor fetches automatically, latest-only per owner; making a key
  hot is a protocol change every node adopts together. Every other key (custom emotes,
  assets, whatever comes) is cold: a cheap row, downloaded only when a GUI feature for that
  key fetches on demand through the same serve-gate leg. One ref per key per owner in the
  committed state — duplicates within one event: first wins. `pixelSize` stays: GUIs lay out
  the avatar/banner before any bytes arrive. Spaces and rooms carry the same entries on their
  metadata diffs (§C.3) — no separate `"icon"` vocabulary.
- **Latest-only, by construction:** only the *committed current state* per owner per hot key
  ever transfers. **The fold commits a dag-verified manifest, and a transfer processor outside
  the fold diffs it against the file store and fetches the hot keys — file handling never
  enters the fold.** Two legs:
    - **Push** happens at publish time, and the event being published *is* the new state, so
      the push leg can only ever carry the latest hot media. After the fold commit (fresh member
      set, same rule as every event author): `FileCarrier.pushFile(fileId, target)` per ACTIVE
      GLOBAL member account — the seal registry mints one seal per target device, drives the
      direct transfer, and deposits the seal at relays when a target looks gone, so an offline
      author's change still propagates. The pull leg is a new input of the existing
      `FilePullCoordinator` (I4) — no second coordinator.
    - **Pull** is triggered by the fold commit, not by message ingest: `AccountMetadataChanged`
      (plus a boot sweep) compares the committed `media_refs` against the files this device
      holds and mints rows only for missing *current* hot refs. Resource references never enter
      `message_attachments`, so the generic ingest-time auto-pull never fires for them —
      historical metadata events and cold keys are inert for transfers. A fresh device syncing
      a long GLOBAL history ingests fifty old avatar events and downloads exactly two files.
    - **Validation is the consumer's (A6).** The fold returns references as published; the
      mechanisms that act on them validate. The transfer processor mints a pull only for a hot
      ref whose declared `totalBytes` is within the small-file cap and whose MIME type is an
      image type — a hacked manifest can never turn the pull leg into a large fetch — and the
      GUI's image decoding bounds pixel dimensions itself (`pixelSize` is a layout hint, not a
      promise). The import-side cap stays as the honest client's behaviour.
    - Push is legal because hot keys are **hard-capped at the small-file limit at import**
      (larger files are refused; the GUI resizes/crops client-side) and small files auto-accept
      on receive — the receive engine's auto-download bypass admits a pushed OFFER for an
      unknown small file with no pending pull. The pushed OFFER and the fold-commit pull row
      race benignly — the bytes dedup by file id; completion clears the pull row through the
      coordinator's existing `FileReceiveEvent.Ready` cleanup (checked in the implementation
      round). A
      rapid re-edit may leave the previous avatar's transfer in flight; `cancelFile` per target
      is the optional janitor.
    - **The spam answer:** a hacked client can churn its own hot keys — each update costs one
      push round, the same cost class as message spam — but it cannot grow the auto-download set (the hot set is fixed),
      cannot make others' cold keys transfer, and cannot exceed one file
      per hot key per owner in anyone's committed state. What remains is ordinary member spam,
      tolerated at 10–20 trusted users like any other.
- **Entitlement:** the serve gate gains one owner-scoped leg alongside its message-scoped
  one: serve a resource file iff the file is in the *committed* `media_refs` with scope room
  R and the requester is an ACTIVE member of R — hot or cold key alike (I2).
  Superseded file ids sit in nobody's committed state, so nothing can chase them.
- **Persistence & recovery:** the bytes live in the file store like any attachment; a fresh
  device (including a recovered one) pulls its own avatar from own-account siblings or any
  holder. Residual, accepted: if nobody ever fetched it and no sibling device exists, the
  reference outlives the bytes and the GUI falls back to initials. A banned account's avatar
  stays readable as history, exactly like its display name.
- **Spaces and rooms get the same mechanism (A5):** space and room metadata diffs (§C.3)
  carry the same entries with the same key vocabulary — `"avatar"` and `"bg"` are hot for
  spaces and rooms too. Push targets the control room's ACTIVE members after its fold commit;
  the gate leg serves a space's or room's committed media to **ACTIVE members of the control
  room** — the catalog is space-wide, so room media is too; READ on a room guards its
  messages, not its icon. Future resources land as cold keys that fetch on demand once their
  GUI ships; a genuinely many-file key (an emote pack) defines its own fetch policy then.

One cost to note honestly: a profile-media update is a permanent GLOBAL node plus one
small-file transfer per member device — bounded at 10–20 users, but the GUI should still
throttle/coalesce profile edits. The event itself stays tiny — references, never bytes.

**Moderation, accepted (A7):** no admin can reset another account's name or avatar — the
subject is always the author. This is a small trusted network; the recourse for abuse is the
ban, not content moderation.

### Recovery-code interaction (A1)

**The export format becomes `YYR2` — the private key only, no display name.** The name in
`YYR1` is redundant once metadata events own the display name. `YYR1` stays decodable (one
branch): a `YYR1` import uses its embedded name as the pre-sync DB seed. Either way the seed
is provisional: the first GLOBAL fold commit overwrites `display_name` from the chain (`AddAccount`, then the latest
metadata event), and a recovered device syncs GLOBAL before
anything else anyway. A `YYR2` recovery has no name before the first fold commit and
`accounts.display_name` is `NOT NULL`, so the seed takes a placeholder: the short form of the
account id (I5).

### Decisions (A)

- **A1 — recovery format:** new exports are `YYR2` (key only); `YYR1` remains accepted, its
  name serving as the pre-sync seed.
- **A2 — text bound, receive-side:** `"name"` is a hard protocol constant; the free-text
  entries are stored verbatim and committed under the node's budget (network-uniform value,
  2 KiB default, whole keys dropped past it). Which keys survive is the sender's concern;
  divergence between differently configured nodes is display-only and accepted.
- **A3 — name-change display:** none. No synthetic "X changed their name" lines anywhere.
- **A4 — resource keys:** arbitrary and bounded, committed as reference rows the fold never
  interprets; a fixed hot-key set (`avatar`, `bg`) is the only thing that auto-transfers,
  latest-only per owner; every other key is cold.
- **A5 — space and room resources:** the same entries ride the space and room metadata
  diffs; the transfer processor and the owner-scoped serve-gate leg are shared; room media is
  served to control-room members.
- **A6 — validation lives with the consumer:** the fold commits references as published; the
  transfer processor checks size cap and MIME before pulling, the GUI bounds image decoding.
- **A7 — no media/name moderation:** the subject is always the author; abuse is a ban matter.

---

## Module B — reactions & pins as DAG nodes

### Payloads

Two new node types, not `Text` extensions — neither is a message with a body, and `Text`
decode must not grow new required fields:

```
Reaction(targetMessageId, reactionKey, op: ADD | REMOVE)    DagPayloadType.REACTION(5)
Pin(targetMessageId, op: ADD | REMOVE)                      DagPayloadType.PIN(6)
```

- `targetMessageId` is a **display hint, exactly like `replyTo`**: not checked against the
  room, may not have arrived yet, creates no causal hold. The node chains on the room's normal
  frontier — reaction traffic never blocks on its target.
- `reactionKey`: a bounded string (Unicode emoji today, custom ids later).
- `op` explicit ADD/REMOVE (never a toggle).
- **Pins are their own kind (B4)** because, unlike reactions, they are gated by authority —
  a fold validates them (§ Authorization), and a reserved reaction key could not be told apart
  from an ordinary reaction by anything but convention.

Pre-fleet compat note, same as `ROOM_EVENT`: an old node fails decode on the type byte and
NACKs `DECODE_FAILED` without storing. Fine; document it.

### Reuse for free

Both are ordinary room-DAG nodes, so they get storage, sync, relay backup, dedup, authorship
classification (`classifyMessageAuthorship`), the render policy (reactions and pins from
hidden authors hide with their other content), and per-account delivery tracking, unchanged.

### Projection & reads

Decoded payload fields are not queryable in SQL, so the engine (at ingest) and the reprojector
gain a `message_reactions` projection table: one row per (room, target, key, author) with the
winning op and node id; pins project into the same table under a reserved internal key. The
winner per (author, target, key) is computed incrementally: a new node replaces the current
winner iff it descends from it, or is concurrent with it and wins the node-id tie-break — so
add/remove/add races converge identically everywhere and a late-synced older node never
overrides a newer one. Aggregation read: for a page of messages, group by (target, key) →
authors-with-ADD, **over renderable rows only** — the same render policy as the page read,
including `messages.authorization` (§C.5). The GUI renders chips and the pinned list from it.

### Authorization

- **Standalone rooms.** Reactions: any ACTIVE member (render policy as for text). **Pins are
  admin-gated room acts validated by the room fold**: the fold already walks every node in
  canonical order (`Text` rides as a no-op); a `Pin` node is checked like `AddAdmin` —
  effective admin at position, not sealed by a demotion — and the fold writes the result to
  `messages.authorization` for `Pin` nodes. A hacked client's pin is stored, synced and never
  counted. The honest client refuses non-admin pins first, in the `MessagingService`
  refusal taxonomy.
- **Space rooms (C).** Reactions and pins gate on the `REACT` and `PIN` access bits, judged by
  the node's era like `WRITE` (§C.5); the honest client refuses with `NOT_PERMITTED`. A
  read-only member *sees* reactions and pins (READ grants the whole DAG) but cannot mint
  valid ones (B1).

### Decisions (B)

- **B1 — view-without-send:** READ grants whole-DAG access; minting nodes needs the matching
  bit. Forged sends are handled by per-message authorization (§C.5).
- **B2 — explicit REMOVE:** state is derivable without counting duplicates.
- **B3 — no wire-level cap; a send debounce instead:** the send path holds a reaction or pin
  for a few seconds (a local config value) before appending, coalescing to the **net state
  change** against what is already published — an add un-clicked inside the window publishes
  nothing. The window flushes on navigation/exit. It lives in the GUI controller (I6); the core stays
  append-on-call.
- **B4 — pins are a validated node kind:** `Pin` is its own payload type, validated by the
  room fold in standalone rooms (admin at position, demotion-seal subject) and by the `PIN`
  bit at its era in space rooms; reactions gate on `REACT` in space rooms.

---

## Module C — spaces

### C.1 Core model — a space is a hidden control room; its rooms are defined from outside

- **A space is one more room-shaped DAG, the space control room**: never listed in the GUI,
  the sole source of everything structural — its members, owner slot and admins, its room
  catalog, its roles and their assignments, each room's access map and settings, and the
  space's and rooms' display metadata. The vocabulary leans into it: spaces contain rooms;
  "server" and "channel" are Discord's words, kept only for comparisons.
- **The space id is self-certifying.** The control room's `roomId` is derived from its
  `SpaceCreated` genesis exactly like a standalone room's
  (`uuidFromHash("YapYapSpaceIdV1" || genesisMessageId || author || createdAt || eventBytes)`,
  mirroring `RoomEvent.derivationBytes`). The random genesis message id is the nonce (the id is
  unguessable even with full knowledge of members, name, creator and time), and the content
  coverage is anti-id-reuse — a forged genesis claiming the same message id derives a
  different id, a ghost, never a fork.
- **Space rooms have no genesis of their own (S6).** A room is *declared* in the control room
  by `RoomDeclared`, and its `roomId` is derived from that node
  (`uuidFromHash("YapYapSpaceRoomIdV1" || declaredMessageId || spaceId)`). Name, type and
  every other attribute live in the catalog; the room DAG carries content only. A space room
  may have **several roots** — the first message on each device that starts the room is a node
  with empty `prevIds`; the next append merges them like any concurrent tips (§C.2 checks this
  against the machinery). There is nothing to compete over: the room's identity is the
  declaration, not a root. `RoomCreated.spaceId` (reserved in room events.md §10) is dropped
  from the codec in C1 — pre-fleet, no live nodes carry it — and `rooms.space_id` is filled
  from the catalog.
- **One correlated edge, one way.** Space-room nodes *claim* the space frontier they were
  written against (§C.2); the space DAG never holds or chains on room content. The one place
  the space side points back into rooms is the **named room tips** on narrowing revocations —
  data in the event body, inert for the control fold, read only by the named room's
  evaluator (§C.2). **GLOBAL and standalone rooms stay uncorrelated and untouched** — no node
  anywhere references GLOBAL; a global revoker holds no room DAGs, and referencing them on a
  broadcast removal would leak which rooms (or spaces) a member occupied. Room-tier
  sovereignty stands.
- **Space rooms are otherwise ordinary rooms**: own DAG, own frontier/sync/render machinery.
  `RoomType.TEXT_CHANNEL` vs `VOICE_CHANNEL` (declared in the catalog, immutable) gate
  ringing (`DefaultCallService.roomTypes`): space text rooms refuse call initiation, voice
  rooms allow it, standalone rooms keep today's behavior. `RoomType` gains a `SPACE_CONTROL`
  wire value for the control room's `rooms` row, filtered from every GUI list like GLOBAL.
- **No cross- *tier* validation:** the space fold never checks global bans; account targets it
  doesn't know are deferred at projection, like room member lists today. A globally banned
  space admin keeps their space authority — exile is the firewall plus the space's own
  members acting (a space ban, §C.4), mirroring "a banned room owner's room keeps
  functioning."

### C.2 The correlated substrate

**Wire shape — DAG format version 2, v1 decoder kept.** The frozen header (message-storage.md
§2) gains one optional field, the **space claim** `(spaceId, spacePrevIds)`: null everywhere
except space-room nodes, where `spacePrevIds` is the control room's frontier the author had
folded at composition. **Every new node is written as v2** (the claim is a presence byte in
the common header, absent on every non-space node) (I7). The v1 read branch stays — stored
nodes are signed bytes and cannot be re-encoded — and the compat case is total: every v1 node
lives in GLOBAL or a standalone room, where the claim is null by construction. A future
network reset may delete the v1 branch; nothing depends on that reset happening. A claim on
an event node kind (global, room or space event) is structurally `REJECTED` (I8). Carrying `spaceId` in
the header (not only the parent ids) lets the engine key holds and route evaluation without a
lookup, before any space parent has arrived. Space parents are stored in their own edge table (`message_space_parents`),
never in `message_parents`, so the room's own ancestry, frontier,
render and serve walks stay exactly as they are.

**The judged era.** A space-room node's era is the closure of everything its room ancestry
claims: `era(n) = closure(spacePrevIds(n) ∪ era(parents(n)))` over the control DAG —
incrementally computable, and well-defined even when ancestors claim incomparable space
tips. Honest authors' claims are true by construction; a forger cannot claim an era older
than what its own ancestry already reveals. "What could this account do in this room at this
message" is then a pure function of the stored sets (§C.5).

**Named room tips — the seal, one level up, one way (S1).** A revocation in the control room
that *narrows* someone's room access carries, in its event body, the room tips its author had
folded, for the rooms it narrows:

- member-level revocations (`MemberRemove`, `MemberBan`, `RemoveAdmin`, `RoleUnassign`,
  `RoleDeleted`) name every room the revoker holds — admins hold all of them;
- room-level revocations (`RoomAccessSet` dropping bits, `RoomSettingSet` archiving or
  disabling a registered setting) name that one room.

The control fold never reads them: they are not parents, they do not gate chainability, they
create no holds in the control room. Only the named room's evaluator reads them, to decide
which content the revocation vouches for (§C.4). Why they are necessary: backward claims can
prove "the author knew *at least* this much", never "*at most*" — a write-revoked member can
write a message onto room tips and a space claim from before the revocation, and that message
is indistinguishable from a genuine one that arrived late. Something written at revocation
time must pin down what counts as "before"; the revoker naming its room tips is that
something, and it is atomic with the revocation. (Letting the first honest post-revocation
room messages vouch instead fails: a forged tip reaching a member who has not synced the
revocation is merged by them and then vouched through them — superseded shapes.) Accepted
collateral: genuine content the revoker had not synced dies with the seal (the room tier's
concurrent-window class, widened by revoker staleness). **No pre-sync before a revocation**
(I9): the revocation names what the revoker holds at that moment — any "wait until synced"
rule would let a member who publishes orphans stall revocations. Accepted metadata exposure:
members without READ on a room see its tip ids in the control DAG — the catalog is space-wide
already. **Size (I10):** each named room's tip list is bounded on decode by
`MAX_WIRE_ID_LIST`, like `prevIds`; the writer fills the event newest-first (local arrival)
up to a byte budget derived from the message frame limit and never refuses — a tip-flooded
room can never make a revocation unpublishable. Tips left out only widen the accepted
collateral (genuine content reachable only through them is sealed).

**Read cuts need no named tips.** Losing READ is about what may leak, not about forgery, so
the bounded serve for a member who lost READ on a room is era-based: serve the room's nodes
whose era does not include the revocation (§C.5). Same accepted concurrent window as the
room tier.

**Several roots per room — checked against the machinery.** The local append already writes
empty `prevIds` into an empty room (`DefaultDagEngine.append`); a root can never be an orphan
and its ancestry is trivially complete; the sync serve walks down from the requested tips and
stops at the requester's known ids, so an unmerged root is itself a tip, advertised in pings
and merged by the next append; render, search and threads page by keyset and never look for
"the" root. Forged backdated roots are ordinary forgeries — judged by era and killed by seals
like any node. Two changes: the engine's structural rule ("only a genesis may have empty
`prevIds`") gains the exception "or the node carries a space claim"; and the genesis-keyed
paths (room projector, provisional `UNKNOWN` rows, `RoomService`) dispatch space rooms away
from the room fold — their `rooms` row comes from the catalog, never `UNKNOWN`. The append
refusal "room holds messages but nothing is chainable" stays: in a space room it fires only
while nodes wait for their space parents, and waiting is correct.

**The orphan/hold/sync delta — scoped to the correlated edge.**

- `ancestry_complete` gains the space-parent dimension: a space-room node is chainable iff its
  room parents *and* its space parents are present and `VERIFIED`. Verdicts are untouched —
  an orphaned node is `VERIFIED` and parked, exactly what orphaning means today.
- A space-parent hold keys the control room from the header's `spaceId`, and gap rows mint **for the control room** —
  candidates: space members ∪ the node's author (they appended off
  that frontier, so they hold it) ∪ ping senders, per the universal accumulation rule.
- Named room tips a device does not hold yet create a hold **in the named room** when the
  evaluator needs them; until they land, the content they decide is `UNRESOLVED` (§C.5).
- **The one deliberate rule flip:** "holds close same-room only; cross-room prevIds are
  malformed" stays in force for every room without a space claim, and becomes "a space-parent
  hold closes when the id arrives in the control room" for space rooms — keyed on the header's
  space claim, so nothing existing observes a difference.
- The chase composes: the claimed space tips land first, then their own missing ancestry is
  fetched by ordinary same-room orphaning inside the control DAG. No new transitive machinery;
  the serve gate is unchanged (the control room is a real room with real membership rows);
  store-don't-drop holds, and every parent is stored in its own room on arrival.

### C.3 Event vocabulary — the control room carries everything structural

`SpaceEventPayload`, a new `DagPayloadType.SPACE_EVENT(7)`; codec mirrors
`RoomEventPayload`; engine classification identical to `RoomEvent` (decode, structural
genesis rule — only `SpaceCreated` may have `prevIds == []` in the control room —
id-derivation check on the genesis, `classifyMessageAuthorship`). The membership kinds share
their fold rules with the room tier (§C.4) but are their own wire kinds, because space
revocations carry named room tips.

Configuration is **per-key diffs, never whole-state replacement (S7)**: concurrent edits to
different keys both survive; on the same key the last in canonical order wins; a null value
deletes the key. Fold-touching configuration and fold-opaque metadata are **separate events**
— only the former can narrow access, so only the former can seal.

| Event                      | Carries                                                              | Authorization (fold, at position)                                                                                                                                                                                              | Narrowing → seals, names tips                                                          |
|----------------------------|----------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------|
| `SpaceCreated`             | initial invite list, initial metadata entries                        | Genesis; any account may create a space (no status gate, like `RoomCreated`); author = owner; listed accounts become `INVITED`; creates the default role (§C.6); targets deferred at projection                                | —                                                                                      |
| `MemberInvite`             | target                                                               | Structural admin; target not banned, not ACTIVE                                                                                                                                                                                | no                                                                                     |
| `MemberJoin`               | nothing — the author is the joiner                                   | Author `INVITED` at position, or `joinPolicy` open at position; not sealed by a withdrawal, a ban or a join-close; author not banned (§C.7)                                                                                    | no                                                                                     |
| `MemberRemove`             | target, optional successor, named tips                               | Admin for others (owner irrevocable); own leave always; owner's leave = handover (room tier's shape: successor ACTIVE, not the leaver, first handover in canonical order wins); on an `INVITED` target it withdraws the invite | yes, on an ACTIVE target (all rooms the revoker holds)                                 |
| `MemberBan`                | target, named tips                                                   | Structural admin; owner unbannable                                                                                                                                                                                             | yes — ban seal (§C.4)                                                                  |
| `MemberUnban`              | target                                                               | Structural admin                                                                                                                                                                                                               | no                                                                                     |
| `AddAdmin` / `RemoveAdmin` | target (+ named tips on remove)                                      | Structural admin; owner irrevocable                                                                                                                                                                                            | `RemoveAdmin`: yes                                                                     |
| `SpaceConfigSet`           | key, value                                                           | Registered keys only: `joinPolicy` (structural admin), `archived` (owner only, §C.8)                                                                                                                                           | closing joins mints the join-close seal; archiving narrows every room (names all tips) |
| `SpaceMetadataSet`         | text entries and media entries (diff)                                | Structural admin; fold-opaque                                                                                                                                                                                                  | no                                                                                     |
| `RoomDeclared`             | type, initial access map, initial settings, initial metadata entries | Structural admin — the catalog entry; the room's id derives from this node                                                                                                                                                     | —                                                                                      |
| `RoomAccessSet`            | roomId, roleId, bits (+ named tips when narrowing)                   | Structural admin                                                                                                                                                                                                               | when bits drop                                                                         |
| `RoomSettingSet`           | roomId, key, value (+ named tips when narrowing)                     | Structural admin; registered keys (`archived`, later content toggles)                                                                                                                                                          | when archiving / disabling                                                             |
| `RoomMetadataSet`          | roomId, text entries and media entries (diff)                        | Structural admin; fold-opaque (name, category, ordering, tags, hidden-roles list…)                                                                                                                                             | no                                                                                     |
| Role lifecycle             | §C.6                                                                 | Structural admin                                                                                                                                                                                                               | `RoleUnassign`, `RoleDeleted`                                                          |

**Space-room DAGs carry content only** — `Text`, `Call`, `Reaction`, `Pin`. A room's display
name is a well-known metadata key (hard-bounded like the account name); categories,
ordering and tags are metadata keys the GUI reads, not event kinds. Narrowing is decided by
the fold's *effect* — whether some member actually lost a bit — not by the event's kind; an
event whose effect narrows a room it did not name mints no seal in that room (fail open to
era-only judgment there, never to killing genuine content).

The catalog must live in the control room because discovery needs it — local `rooms` rows
are projections of DAGs already held and cannot say what to sync. Content claiming a room id
that no declaration derives is a ghost: no access rows → no serve, no fan-out, no render.

### C.4 The seal kernel and the control fold — reuse, generalized

Three seal-bearing tiers now exist, so the room tier's rule of three (room events.md §4)
fires: the seal algebra is extracted instead of written a third time.

- **Seal kernel (extracted from `RoomFold.kt`):** a seal is `(kind, principal, node,
  scope)`; the kernel owns minting (first in canonical order defines it), `sealed`,
  `mutuallyRevoked`, `effectiveAdmin`, the restart-to-fixpoint driver and the oscillation
  ranking. The global fold keeps its own walk (devices, bans with cascade sources); today the
  global and room tiers each carry a copy of the restart driver, and the extraction makes one
  generic `inline` driver that both use (inline so the global tier's suspend walk runs inside
  it) (I11). The room fold and the control fold run on the kernel.
- **Membership rules (extracted):** the `MemberRemove` (with the owner handover) /
  `AddAdmin` / `RemoveAdmin` handlers move into functions both the room fold and the control
  fold call. The room fold keeps its forced `MemberAdd`; the control fold replaces it with
  the voluntary `MemberInvite` / `MemberJoin` pair (§C.7) and adds the `INVITED` status. The
  room fold becomes kernel + membership rules (+ `Pin` validation, Module B); the control
  fold becomes kernel + membership rules + the space handlers.
- **Seal kinds in the control tier:**
    - **demotion** (room tier's, interval-scoped): voids admin-gated acts outside the
      demotion's ancestry; minted by `MemberRemove` / `RemoveAdmin`;
    - **ban** (global-style scope, but reversible): voids *every* event by the target outside
      the ban's vouching set — admin acts, `MemberJoin`s, and room content (through the named
      tips); `MemberUnban` opens a new interval like a re-grant, so the target's events after
      the unban count again; while banned, `MemberInvite` and `MemberJoin` of the target are
      ignored;
    - **invite withdrawal** (target-scoped): `MemberRemove` on an `INVITED` account voids that
      account's `MemberJoin`s outside its ancestry — a join racing the withdrawal dies unless
      the withdrawer had already seen it;
    - **join-close** (event-kind-scoped): a `joinPolicy` close voids `MemberJoin`s outside its
      ancestry — genuine pre-close joins are ancestors of the close and survive, backdated ones
      die;
    - **access narrowing** (cross-DAG): voids room content whose required bit the revocation
      removed, per the rule in §C.5.
- **Mutual destruction** stays confined to structural admins: below that level there is no
  authority to undermine, so roles mint no duels. Owner irrevocable, first handover wins.
- **The fold records what it applied.** Besides the final shadow state, the replay outputs
  the set of events it applied. The state at an era is those applied effects ∩
  `closure(era)` re-applied in canonical order without authorization checks — never a fresh
  fold over the closure alone (positional validity depends on concurrent earlier nodes, and
  later seals void backdated grants inside the closure). Memoized per era.
- **Fuzzers:** the room and control folds run paired dynamics fuzzers on the shared kernel (any kernel fix re-runs both,
  plus the global fuzzer for the shared driver); the space-room
  evaluator gets a **two-DAG** fuzzer (room nodes + space nodes + claims + named tips; oracle
  over eras, seal discrimination, the staleness-collateral windows, and the quiet-room sibling
  forgery).

### C.5 The space-room evaluator — access rows and per-message authorization

Space rooms run no fold of their own: no room event exists in them to fold. The evaluator
derives two outputs from the control fold, on every control-room commit (and on room ingest
for the affected nodes):

**Current access — `room_members`.** From the control state as it is now:

- READ → `ACTIVE` row (structural admins always), with an **effective-bits column**
  (`WRITE` / `REACT` / `PIN`) — read by the honest-client refusals and the GUI (composer,
  reaction and pin actions);
- READ lost → `REMOVED` row, boundary column = the revocation node that removed it; the
  bounded serve gives the room's nodes whose era does not include that node;
- never READ → no row → generic NACK, never-member semantics.

Every existing access reader (serve trichotomy, `DefaultMessagingService` fan-out, ping
frontier filter, candidate resolution, call presence) enforces space access unchanged. The
commit skips the defensive `deleteRoomMembersNotIn` sweep for space rooms (implementation
trap: it would delete the evaluator's rows). Rows land from the catalog alone — a newly joined
member's rows exist before any content arrives.

**Historical validity — `messages.authorization`.** A nullable column, one value per message:
`NULL` (not applicable — standalone-room text), `VALID`, `INVALID`, `UNRESOLVED` (the era's
space parents or a deciding seal's named tips are not here yet; hidden until judged). For a
space-room node n by account A in room R, requiring bit b (`WRITE` for text and calls, `REACT`
for reactions, `PIN` for pins):

1. A holds b in R at `era(n)` (state at era, §C.4) — where effective bits are the union over
   A's roles and the default role, `WRITE`/`REACT`/`PIN` require `READ`, admins hold
   everything, and the room's or the space's `archived` flag ANDs out `WRITE`/`REACT`/`PIN`
   for everyone, admins and owner included; and
2. no seal kills it: n is void iff some revocation r removed b from A in R (by the fold's
   effect), r ∉ `closure(era(n))`, R is named by r, and n is not in r's vouching set for R (the named tips and their
   ancestors). A ban counts as removing every bit.

Validity depends on the node, its ancestry and later seals — all stored data, so every device
computes the same answer, and a later control commit can flip it (the seal doctrine). The
column exists so SQL render pages can filter: standalone rooms get by with status rows and the
removal closure because membership is their only right; space rooms have independently
revocable bits that a status row cannot express. In space rooms visibility reads the column
alone — an author who left after valid writes still renders. Writers: the space evaluator for
space rooms, the room fold for `Pin` nodes in standalone rooms (Module B); a set-based update
per commit. The reprojector never touches it.

Honest-client refusals (`NOT_PERMITTED` on text, call, reaction and pin sends without the bit)
remain the first line; the column is what makes forged sends a derivable fact instead of a
judgment call.

### C.6 Roles — structural authority, access-only roles

**Level 1 — structural (fixed vocabulary): OWNER / ADMIN / MEMBER.** Admins manage members,
bans, roles, the catalog, access maps, settings and metadata; they read and write everything.
This is the only level where authority exists, so it is the only place demotion seals and
duels run.

**Level 2 — roles (arbitrary, access only).** A role is an id with display metadata and
nothing else; per room it grants a set of bits on the room's access map. Bits today: `READ`,
`WRITE`, `REACT`, `PIN` (voice rooms: `LISTEN ≡ READ`, `SPEAK ≡ WRITE`). Effective bits are
the union over held roles plus the default role — no deny, no ordering. A role holder can
never undermine anyone's authority: they never author an authority event.

**The default role.** Created by `SpaceCreated`, its `roleId` derived from the space id; every
ACTIVE member holds it implicitly — never stored as an assignment, never assigned, unassigned
or deleted; kicks and bans remove it with the membership. Its name and metadata are editable,
and its access is edited like any role's with `RoomAccessSet(room, defaultRoleId, bits)` —
adding bits is a plain change, removing them is narrowing (seals, names the room's tips).
New rooms set its initial entries through `RoomDeclared`'s initial access map. There is no
"switch the default role" event: editing its bits does everything a switch would, without a
revocation path of its own.

**Role lifecycle:**

| Event                                 | Fold effect                                                            | Narrowing                          |
|---------------------------------------|------------------------------------------------------------------------|------------------------------------|
| `RoleCreated(roleId, metadata)`       | role exists; `roleId` random, never reused                             | no                                 |
| `RoleMetadataSet(roleId, entries)`    | none — fold-opaque (name, colour, order, hoist)                        | no                                 |
| `RoleAssign(account, roleId)`         | assigned, iff the account is ACTIVE and the role exists at position    | no                                 |
| `RoleUnassign(account, roleId)`       | removed                                                                | yes, where bits were actually lost |
| `RoomAccessSet(roomId, roleId, bits)` | one access-map key                                                     | yes, for that room, when bits drop |
| `RoleDeleted(roleId)`                 | final: drops its assignments and map entries; later references ignored | yes, where holders lost bits       |

`MemberRemove` / `MemberBan` clear assignments; a re-joined member starts with the default
role only (mirrors "re-add starts as MEMBER"). Concurrent assign/unassign of the same pair:
last in canonical order wins, and an unassign that actually narrows seals.

**Visibility is not a wire bit.** A hidden-roles list lives in the room's fold-opaque
metadata because it never touches the DAG; the catalog syncs wholesale to every space member,
so hiding is GUI-level politeness and `READ` (no rows → no serve, no render) is the real
confidentiality boundary. Future per-role content gates land as new bits on the access map,
judged by era like the existing ones.

### C.7 Invites & joins

**Joining is always voluntary (S4).** Nobody is put into a space: an account becomes a member
only by authoring its own `MemberJoin`. What differs between closed and open spaces is which
joins the fold accepts.

- **Closed (private) spaces** (`joinPolicy` closed, the default): an admin publishes
  `MemberInvite(target)`, and the fold gives the target the **`INVITED`** status — no access
  rows, not counted as a member, nothing granted. The invite fans out to the members like any
  event; the target learns of it through a **space offer** (I12) — a point-to-point message
  payload carrying the join's parents and the candidate accounts, never the DAG node itself. The target accepts by
  authoring a `MemberJoin`
  whose `prevIds` include the invite node; the fold moves them `INVITED` → `ACTIVE`. Only
  admin invites work, because only an admin can author a valid `MemberInvite`.
- **Open (public) spaces:** a `MemberJoin` is valid without an invite. Any member's invite
  works, and in practice it is only a template — the space id, a control-room frontier and the
  candidate accounts, delivered as the same space offer; the joiner fills in their own
  identity, signs, and sends the node to the candidates.
- **No invite key.** The invite names its target account, so nobody else can use it — there
  is no secret to keep. Single use follows from the binding: the first valid join makes the
  account `ACTIVE`, later joins by it are duplicates, and re-joining a closed space after a
  leave needs a new invite. (The earlier rejection of invite keys was about a key checked *outside* the DAG, where a
  stale key plus a backdated join looks exactly like a genuine
  pre-close join; here the invite is a DAG node, judged by position and sealed like every
  other admin act.)
- **Withdrawing and expiring.** `MemberRemove` on an `INVITED` account withdraws the invite (the withdrawal seal, §C.4);
  a ban or a demotion of the inviting admin act through the
  existing seals. An invite never accepted simply stays `INVITED`; a client-side TTL hides
  stale invites in the GUI, and admins can withdraw them.
- **Old templates are handled by the seals:** if an open space closed after the template's
  frontier, the join predates the close and the join-close seal kills it — also when it was
  reopened later (the joiner needs a fresh template); an ancient template to a space that
  never closed adds one old tip, merged by the next append — harmless. A client-side TTL on
  templates is UX, not security.
- **Mechanics:** the joiner's engine gets a dedicated append (like `createRoom`) that accepts
  parents it does not hold — the node is stored as an orphan with gap rows whose candidates are
  the invite's accounts. The candidates hold every parent, so the join chains and folds at
  once; once the joiner is `ACTIVE`, the ordinary serve gate serves them the control room and
  every room they can read — no serve-gate exception exists. Declining is simply not joining (a local dismiss in the
  GUI). "Public" means public within the network: an outsider cannot
  inject without a mesh member relaying.
- **Standalone rooms keep their forced `MemberAdd`.** The same invite/join pair could replace
  it later; that is a room-tier change, deliberately outside this module.

### C.8 Space lifecycle

- **Creation:** any account creates a space; its author is the owner, like a room's creator.
  `SpaceCreated` has no account-status gate (a genuine pre-ban creation synced late must
  verify), so ghost spaces from a globally banned account are the same bounded residual as
  ghost rooms. The initial list is a list of invites — even the first members join
  voluntarily.
- **Running it:** admins invite, ban, manage roles, the catalog and metadata; the owner slot
  passes on only by the handover, as everywhere else.
- **Archive — owner only, reversible.** `SpaceConfigSet(archived)` may be set and cleared only
  by the owner. While archived, every room is read-only for everyone, admins and owner
  included (`WRITE`/`REACT`/`PIN` ANDed out, §C.5). The access maps and each room's own
  archived flag are untouched, so unarchiving restores exactly what was there. Archiving
  removes bits from everyone in every room, so it is a narrowing revocation: it names every
  room's tips, and content outside its vouching set is sealed like after any revocation.
  Structural management stays live in an archived space — admins can still invite readers,
  kick, ban, edit metadata and roles, the owner can still hand over, and members can always
  leave: a read-only archive is still useful when access can be adjusted.
- **Lost owner, accepted.** The owner slot is irrevocable (the room tier's repair guarantee),
  so an owner who loses every device without a recovery code leaves a space that can never be
  archived or unarchived again; admins keep running everything else. An owner who expects to
  leave hands ownership over first; recovery codes cover device loss. Harmless residual.
- **No deletion.** Every member holds the bytes, so archive is the strongest act a space has,
  exactly as for rooms. What a member may want after leaving is a **local "forget this
  space"** that drops the data from their own devices — a device-local cleanup, never an
  event, so store-don't-drop on the DAG is untouched. It belongs to the GUI and is a later
  item, not part of this design.

### C.9 Discovery & sync

The control room is a real room: FK, gap machinery, ping threading and universal candidate
accumulation all apply. A dedicated engine genesis method for `SpaceCreated` (mirroring
`DagEngine.createRoom` — the caller never supplies a roomId) mints the id, ensures the
`rooms` row (`RoomType.SPACE_CONTROL`) and stores the genesis `VERIFIED`; `RoomDeclared`
appends through the ordinary control-room publish path and creates the declared room's
`rooms` row on commit. A new member's control-room sync brings the catalog, the evaluator
writes their access rows, and for every room they can read but hold nothing of, the device **probes the room's readers
for frontiers** (I31) — an immediate ping probe whose reply
carries the responder's room frontiers, which feed the ordinary frontier sync — no waiting for
a ping interval per room. The cross-room gap chase of §C.2 covers space
prefixes that arrive out of order. One wiring addition: `SyncCoordinator.refreshCandidatesFor`
listens to the space side's `stateChanges` for every affected room (the room projector's flow
cannot see those membership changes).

### Superseded shapes (recorded so they are not re-derived)

- **Uncorrelated two-level design** — room-local `AccessGrant`/`AccessRevoke` events, a
  commit join against the control-room projection, the kick's per-room courtesy fan-out,
  room-local boundary nodes. Superseded: the fan-out is crash-fragile (partial kicks), write
  authorization against space state is unverifiable without correlation, and a boundary node
  in another room's DAG is unwalkable by the per-room closure machinery.
- **Mesh-wide correlation** — rooms and spaces claiming GLOBAL. Superseded: a global revoker
  cannot vouch rooms they do not hold, and naming them on a broadcast removal would leak
  which rooms (or spaces) a member occupied. Claims without a tier-legitimate revoker are
  decorative.
- **The Discord permission lattice** — `ServerPermission` enum, roles as permission bundles,
  ALLOW/DENY triples with a resolution order, permission-scoped seals. Superseded by the
  two-level split: below the structural level there is no authority, so there is nothing to
  duel over; access is bits on the access map, judged by era.
- **Down-merged room tips as control-DAG parents** (the second round). Superseded: a member
  without READ on a room can never fetch its tips, so every revocation — and every control
  event after it — would stay unchainable on their devices, freezing their view of the space.
  Named tips are inert for the control fold (§C.2).
- **No write seals, era-only judgment.** Rejected: a write-revoked hacked client could
  backdate writes forever, and the ban could not void content outside its seal.
- **Room-side vouching by the first post-revocation messages.** Rejected: a forged tip merged
  by a member who has not synced the revocation gets vouched through them — laundering via an
  innocent stale device.
- **Space rooms with their own genesis** (`RoomCreated` naming a `spaceId`, or a dedicated
  `SpaceRoomCreated`). Superseded: the genesis-vs-declaration ordering is circular unless the
  derivation excludes the space claim, and a separate genesis kind reintroduces competing
  geneses for one declaration. The declaration *is* the room's identity.
- **Whole-state `RoomUpdated` / `SpaceUpdated`.** Superseded by per-key diffs with
  fold-touching configuration and fold-opaque metadata in separate events: concurrent admin
  edits no longer silently drop each other, and narrowing is a property of one key.
- **The space id as the invite** (with an open-space serve exception and a joiner who must
  find someone to ask). Superseded by the template `MemberJoin` for open spaces and the
  `MemberInvite` / `MemberJoin` pair for closed ones.
- **Invite keys** — an out-of-band key checked at join time, or an `InviteCreated` event
  carrying a key's hash. The first is rejected: a stale key plus a backdated join is
  indistinguishable from a genuine pre-close join. The second works but adds a secret to
  handle and protect where the invitee's account already does the job — superseded by
  `MemberInvite(target)`.
- **Forced `MemberAdd` in spaces.** Superseded: joining is voluntary; an admin invites, the
  target joins. (Standalone rooms keep `MemberAdd` for now.)
- **A permanent, non-reversible archive ("freeze")** — a seal over every later event, so even
  the unfreeze is ignored. Enforceable, but it guarantees almost nothing (every member holds
  the bytes, and a regretful owner can start a new space); left out, additive later since the
  seal kind exists.
- **Admins archiving the space** (to avoid a lost-owner single point of failure). Rejected: an
  admin could freeze a space the owner cannot reach to undo; owner-only with the lost-owner
  residual accepted.
- **A switchable default-role pointer** in the space configuration. Superseded by the fixed
  default role created at genesis: a switch would need its own seal and a rule against
  deleting the current default, and editing the default role's bits does everything a switch
  would.
- **Kicks without bans in open spaces.** Superseded: a kicked member re-joins at once with
  `MemberJoin`; the ban is what makes removal stick.

### Decisions (S) — third and fourth review rounds

- **S1 — one-way correlation with named tips:** space-room nodes claim the space frontier;
  narrowing revocations name the room tips of the rooms they narrow; the control fold never
  reads them. Read cuts are era-based and need none.
- **S2 — reuse the fold:** the seal algebra and the membership rules are extracted from the
  room fold (rule of three); the control fold is kernel + membership rules + space handlers;
  the space-room side is an evaluator, not a fold.
- **S3 — bans:** `MemberBan` seals every event by the target outside its vouching set (admin
  acts, joins, room content); `MemberUnban` reopens like a re-grant.
- **S4 — joining is voluntary:** closed spaces: admin `MemberInvite(target)` → `INVITED`,
  the target's own `MemberJoin` → `ACTIVE`; open spaces: any member's template `MemberJoin`.
  No invite keys; withdrawal by `MemberRemove` on the invitee; old templates die by the
  join-close seal; client-side TTLs are UX.
- **S5 — vocabulary:** spaces and rooms everywhere; Discord is only a comparison.
- **S6 — space rooms are declared, not created:** no room genesis; the id derives from
  `RoomDeclared`; several roots per room are fine.
- **S7 — configuration as per-key diffs:** fold-touching configuration and fold-opaque
  metadata are separate events; narrowing is decided by the fold's effect.
- **S8 — authorization lives on the message:** `messages.authorization` holds per-message
  validity (space evaluator; room fold for standalone pins); current access lives on
  `room_members` (status + effective bits).
- **S9 — roles:** access-only, union of bits, a fixed default role created at genesis and
  edited like any role, the lifecycle of §C.6.
- **S10 — archive, not deletion:** `archived` is a registered room setting that ANDs out
  `WRITE`/`REACT`/`PIN`; reversible; every member holds the bytes, so no stronger deletion
  exists.
- **S11 — space lifecycle:** anyone creates a space and owns it; ownership passes only by
  the handover; the space archive is an owner-only, reversible `SpaceConfigSet(archived)`
  that makes every room read-only for everyone while structural management stays live; no
  permanent freeze; the lost-owner residual is accepted; no deletion — a local "forget this
  space" is a later GUI item.

Open: none in the design. Later, outside this module: voluntary joins for standalone rooms,
and the device-local "forget this space".

### Decisions (I) — implementation round (December 2026)

Settled while mapping the design onto the code. The plan files reference these by number.

- **I1 — text entries, no JSON:** account, space, room and (C2) role metadata are bounded
  lists of `MetadataEntry(key, value)` string pairs in the hand-written codec (kotlinx.serialization stays config-only).
  Whole-replace for accounts; per-key diffs for
  spaces and rooms, where a null value deletes the key. Only shape is a protocol constant:
  keys 1–64 bytes of `[a-z0-9._-]`, no duplicate keys in one event; display names (account
  `"name"`, room and space `"name"`) 1–64 chars and at most 256 bytes, not blank (the name
  decides which event applies, so it must be identical everywhere). **Amounts are not
  constants:** entry and media counts are bounded on decode only against the bytes left in the
  frame (as `WireExtensions.read` does), and how much text a node commits is the network
  budget (I3) — so no limit on *how much* metadata exists is buried in the code.
- **I2 — one `metadata_entries` and one `media_refs` table** for accounts, spaces and rooms:
  typed subject (`ACCOUNT` / `SPACE` / `ROOM` + id) and a scope room (GLOBAL for accounts, the
  control room for a space and its rooms). The serve-gate leg is one rule: serve a file in
  `media_refs` with scope R to an ACTIVE member of R. Push targets are R's ACTIVE members.
  Request candidates: the subject account first for account media, then every ACTIVE member
  of R — in a healthy network every member holds hot media.
- **I3 — the text budget** (2 KiB default) is `OrchestratorConfig.metadataBudgetBytes`, exposed
  as a `FieldSource.NETWORK` setting.
- **I4 — media transfers reuse the file coordinator:** the pull leg is a new input of
  `DefaultFilePullCoordinator` (a `media_refs` change flow plus its boot sweep, calling the
  existing automatic-pull path after the size/MIME check); the push leg is one shared helper
  the global and the space projectors call after their publish commit.
- **I5 — `YYR2` placeholder name:** the short form of the account id until the first GLOBAL
  fold commit.
- **I6 — the reaction/pin debounce lives in the GUI controller** (composeApp); core
  `react` / `pin` append on every call.
- **I7 — DAG format v2 for every node:** the space claim is a presence byte in the common
  header. The v1 read branch stays for stored and old-peer nodes; a future network reset may
  delete it, but nothing assumes the reset.
- **I8 — a claim on an event kind** (global, room, space event) is structurally `REJECTED`.
- **I9 — no pre-sync before a revocation, no GUI warning now.** A `[Finishing touches]` TODO
  records a possible warning about *recent* open sync rows in the rooms a revocation names —
  recent only, because a permanently missing message leaves a sync row forever.
- **I10 — named tips:** each room's list is bounded by `MAX_WIRE_ID_LIST` on decode; the writer
  fills newest-first (local arrival) up to a byte budget derived from the message frame limit
  and never refuses.
- **I11 — one generic fixpoint driver:** an `inline` restart-to-fixpoint function in
  `orchestrator/fold/seal/` replaces the global and room copies; the global walk stays
  suspend inside it.
- **I12 — invites travel as a space offer:** a third message payload family,
  `MessagePayloadFamily.SPACE_OFFER(3)` (a sibling of `DAG` and `SYNC`; the name avoids the
  bootstrap `INVITE` kind), with its own type byte. It carries the space id, the join's
  parents (for a closed space including the `MemberInvite` node), the candidate accounts and
  a display hint. Push-only and point-to-point, relayed like any message; a lost offer is
  re-sent by the inviter. The receiver keeps it in a device-local `space_offers` inbox keyed
  by (space, inviter), which backs the pending-invite list and its TTL — a network setting (`spaceOfferLifetime`, 2 days
  default), so every member expires offers alike. The `MemberInvite`
  node itself is never pushed to the invitee.
- **I13 — the offer's display hint is unverified** until the join lands: the space name only (media cannot be fetched
  before the invitee is ACTIVE in the control room).
- **I14 — `RoomMemberStatus` gains `INVITED` and `BANNED`** (control-room rows only). Every
  access reader filters on `ACTIVE`; the `REMOVED` legs treat `BANNED` alike, with the ban node
  as the boundary.
- **I15 — voice rooms:** `Call` nodes require `READ` (listening means writing a `Call`
  JOINED node); `SPEAK` gates sending audio — the honest client stays muted and receivers'
  `CallMediaRouter` drops tracks from non-speakers. Typing indicators require `WRITE`,
  checked by receivers.
- **I16 — `SpaceId` value class** over the same uuid as the control room's `RoomId`.
- **I17 — GUI API:** a new `SpaceService` in `OrchestratorRuntime` (spaces, room tree,
  members, roles, offers, mutators); `RoomService.rooms` keeps standalone rooms only; a space
  room is listed only where the member has `READ`; room details carry the effective bits.
- **I18 — persisted eras and incremental judging:** `message_eras(message_id, space_node_id)`
  holds each space-room node's reduced era antichain, written once when the node becomes
  chainable (it depends only on signed, immutable data). A control commit re-judges only the
  content of affected accounts — the subjects of every event the control fold newly applied
  or stopped applying, plus the holders of any role such an event touched; space-wide changes (default-role access, the
  space archive, room settings) re-judge the affected rooms whole. A
  room ingest judges the new node from its parents' stored eras. The control fold itself stays
  a full replay to the fixpoint, like the global and room folds (a late concurrent event can
  sort earlier and seals flip earlier verdicts, so no prefix can be cached).
- **I19 — claim consistency, each `INVALID`:** content in a declared space room without a
  claim; content claiming another space; content in a room no declaration derives (ghost).
- **I20 — missing named tips:** the evaluator mints plain sync rows in the named room (no hold
  row — no orphan exists there); the content they decide stays `UNRESOLVED` until they land.
- **I21 — reactions and pins converge by group recompute:** the winner per (author, target,
  key) is recomputed over the whole group — the maximal nodes by ancestry, node id breaking
  ties — on insert and whenever a group node's ancestry completes; the reprojector rebuilds
  every group. (A purely incremental compare at insert can misjudge an orphan as concurrent.)
  Pins share `message_reactions` with a `kind` column instead of a reserved key; the target and
  key are mirrored as projected `messages` columns (`mark_target`, `mark_key`, like `reply_to`)
  so the group is plain SQL.
- **I22 — render predicate:** space rooms render `authorization = 'VALID'` only (so `NULL` —
  not judged yet — hides); standalone rooms keep the membership predicate and additionally
  require `authorization IS NULL OR 'VALID'`. `REACTION` and `PIN` rows never render as
  messages.
- **I23 — space-claim tips:** the append writes the control-room frontier, bounded by
  `MAX_WIRE_ID_LIST` exactly like `prevIds`.
- **I24 — space-room `rooms` rows:** the engine keeps writing the provisional `UNKNOWN` row (the
  messages FK needs it); the space projector's catalog commit sets the declared type and
  `space_id`. The room projector skips `SPACE_CONTROL` rooms, rooms with a `space_id`, and
  ingests of claimed or `SPACE_EVENT` nodes.
- **I25 — membership rows:** the space projector writes the control room's `room_members`
  (statuses incl. `INVITED` / `BANNED`); the evaluator writes the space rooms' rows with a new
  nullable `access_bits` column. A space room's `REMOVED` boundary is the revocation node in
  the control room, and its visibility scope is a new `VisibilityScope.BeforeRevocation`.
- **I26 — one sync entry point for targeted rows:** `SyncCoordinator.requestFrontierSync`
  takes a candidate set; named tips, the joiner's parents and the ping path all use it.
- **I27 — space-parent orphans:** `IngestResult.BecameOrphan` carries the missing space
  parents separately; the sync coordinator files them under the control room.
- **I28 — role lifecycle kinds arrive in C2** (no wire stubs in C1); C1 derives the default
  role id (`uuidFromHash("YapYapDefaultRoleV1" || spaceId)`) and supports only it.
- **I29 — authorization changes reach open windows:** the evaluator (and the room fold for
  standalone pins) publishes the room ids whose `authorization` values changed; open message
  windows re-read the affected items in `displayItems`.
- **I30 — one migration per module** (`2.sqm` A, `3.sqm` B, `4.sqm` C1, `5.sqm` C2 if C2 needs
  schema), each with the `CREATE TABLE` changes mirrored in the `.sq` files.
- **I31 — discovery by frontier probe, not catalog-minted sync rows:** a sync row needs a
  target message id, and a device that holds nothing of a room knows none. When the local
  account's access rows gain a room it holds no messages of, it asks routing for an immediate
  ping probe to the linked devices of every account its own evaluator lists ACTIVE in that
  room — the control-room members holding READ there (only they can serve it; a member without
  READ would answer with nothing), all of them rather than only admins, so one offline admin
  blocks nothing (`MessageCarrier.probeFrontiers`, reusing `PingProvider.pingPeer`); the reply's room
  frontiers drive the existing frontier sync. Peers not linked at that moment are covered by
  the ping a link opening already sends. No new sync verb.

---

## Build order & sequencing

1. **A** — `UpdateAccountMetadata` codec (text entries + resource manifest) + fold rule + the
   receive-side projection policy + `metadata_entries` / `media_refs` commit + the
   latest-only transfer surface (push leg via `FileCarrier.pushFile` per GLOBAL member;
   fold-commit pull trigger with the consumer-side size/MIME check; the serve gate's
   owner-scoped leg; small-file-capped hot-key import) + AccountService write + `YYR2` export
   with `YYR1` kept decodable.
2. **B** — `REACTION` and `PIN` payloads + classification + `message_reactions` projection (incremental winner rule) +
   aggregation reads + the `messages.authorization` column with
   the room fold validating standalone-room pins + the send debounce.
3. **C1** — the substrate: header format v2 for every node with the v1 decoder kept (space claim),
   `message_space_parents`, the hold/sync rule with its scoped flip, the structural-rule
   exception for space-room roots, the genesis-path dispatch; the seal-kernel and
   membership-rule extraction (each its own mechanical commit, proven by the existing room and
   global fuzzers run unchanged); `SPACE_EVENT` codec + classification + the control fold (membership with `INVITED`,
   invites and joins, bans, withdrawal and join-close seals,
   config/metadata diffs, the owner-only space archive, catalog, the default role); the
   space-room evaluator (access rows with effective bits, `authorization`, era-based bounded
   serve); the joiner's dedicated append; `spaces` table + discovery/sync wiring; the fuzzers (paired folds, two-DAG
   evaluator). GUI: space list, joinable rooms, calls on voice rooms
   only.
4. **C2** — custom-role events (§C.6 lifecycle, purely additive on the C1 mechanism) + the
   send/react/pin refusals on the role bits. GUI: role editor.
5. **C3** — remaining GUI (member management and bans, join policy, sending and accepting
   invites with the pending-invite list, room and space archive, the archived tab).

Guide.md updates that land with the same changes: §4 ownership rows (`spaces`; `room_members`
gaining the space evaluator as a writer and the effective-bits column; `messages.authorization`
with its writers; `message_space_parents`; `message_eras`; `message_reactions`;
`metadata_entries` / `media_refs` with the global fold and the space projector as writers;
`space_offers`), the file doc's serve-gate section (the owner-scoped media leg) and config note (the network-uniform
metadata bound), §8 not-done list. Schema changes ship with `.sqm`
migrations (FKs off + `foreign_key_check`); the DAG header change ships as format version 2
with the v1 decoder kept (written for every node), updating message-storage.md §2 in the same
change. room events.md
gets the `RoomCreated.spaceId` removal and the seal-kernel extraction note; the recovery-code
doc and codec comments get the `YYR2`/`YYR1` framing.
