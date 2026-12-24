# Spaces, account metadata & reactions — backend design sketch

Status: **design converged** (December 2026). Modules A and B are settled end-to-end. Module C
was redesigned after the first implementation round: the space is policy and its rooms are
ordinary rooms holding the authority, so every judgment stays inside one DAG (decisions R1–R21).
The shapes earlier rounds superseded are recorded at the end of Module C so they are not
re-derived. The implementation round settled the code-level choices, listed in **Decisions (I)**
(those the redesign superseded are marked). The implementation plan is
[`plan.md`](../../history/spaces/plan.md) with one file per module ([`plan-F.md`](../../history/spaces/plan-F.md), [`plan-A.md`](../../history/spaces/plan-A.md),
[`plan-B.md`](../../history/spaces/plan-B.md), [`plan-C.md`](../../history/spaces/plan-C.md)); landed behaviour moves into
`../guide.md` / the layer docs per the same-change rule.

Related: [`../guide.md`](../../guide.md) (§4 data ownership, §8 not-done list), [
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
    - **C1** — the room-tier extensions every room gets (invites and joins, bans, access bits
      and settings, the concurrency rule, the per-bit render predicate), the control room's
      vocabulary and catalog, the space offer, the reconciler, and the services.
    - **C2** — custom roles on top (the role lifecycle events and the editor); the default
      role exists from C1.
    - **C3** — GUI (space list, room tree, role editor, member management, join policy UI,
      archived tab).

Suggested landing order: **F → A → B → C1 → C2 → C3.** F is the forward-compatibility groundwork (§C.10) and lands
first; A and B are small and independent; C1
extends the room fold, which every room runs, and should land with only the default role.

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
and their rooms) (I2). One row per (subject, scope room) × key: the scope room is part of the primary key, so
another space's control room writing the same room or role id fills its own rows and never touches this space's. All
three are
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
  interprets. What is *not* arbitrary is the **fixed hot-key set** (`avatar`, `bg`, `icon`, `banner`) — the
  only keys the transfer processor fetches automatically, latest-only per owner; making a key
  hot is a protocol change every node adopts together. Every other key (custom emotes,
  assets, whatever comes) is cold: a cheap row, downloaded only when a GUI feature for that
  key fetches on demand through the same serve-gate leg. One ref per key per owner in the
  committed state — duplicates within one event: first wins. `pixelSize` stays: GUIs lay out
  the avatar/banner before any bytes arrive. Spaces and rooms carry the same entries on their
  metadata diffs (§C.3), under the space keys `"icon"` and `"banner"` (below).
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
      (larger files are refused; the GUI resizes/crops client-side). There is no auto-download
      bypass: a pushed OFFER is admitted only when the receiver already holds a pull row for that
      file, and the fold commit of the metadata event creates that row. An OFFER with no pull row is
      refused (`FILE_OFFER_UNWANTED`, not retryable) and the pull leg fetches the file from the author
      or any GLOBAL member, exactly as for message attachments. The pushed OFFER and the fold-commit pull row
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
  Accepted residual: a member may name any file id as its media, including an image attachment of a private
  room it can read. File ids are content hashes, so this equals re-uploading those bytes as its avatar, which no
  provenance rule can prevent; it is the same residual as re-posting the file.
- **Persistence & recovery:** the bytes live in the file store like any attachment; a fresh
  device (including a recovered one) pulls its own avatar from own-account siblings or any
  holder. Residual, accepted: if nobody ever fetched it and no sibling device exists, the
  reference outlives the bytes and the GUI falls back to initials. A banned account's avatar
  stays readable as history, exactly like its display name.
- **Spaces and rooms get the same mechanism (A5):** space and room metadata diffs (§C.3)
  carry the same entries; the space's own keys are `"icon"` and `"banner"` (`SpaceMediaKeys`), hot like the
  account's `"avatar"` and `"bg"`. `SpaceService.setSpaceMedia(spaceId, changes)` (admin) takes a map keyed by media
  key (`ProfileImageChange`: keep, remove, replace with a picked image) and imports the images through the same
  `ProfileImageImporter` as `AccountService.updateProfile` (image mime type, within the small-file limit, pinned and
  confirmed once the `SpaceMetadataSet` is published, released when the write throws; one `publish` call does it all and
  a refusal is an `ImageRefusal` carried as `SpaceEventRefusal.Image` / `ProfileUpdateRefusal.Image`); any well-formed
  key is accepted, so further media need no API
  change, and `SpaceDetails.media` lists the committed pictures by key. Push targets the control room's ACTIVE members
  after its fold commit;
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
  divergence between differently configured nodes is display-only and accepted. Every honest writer (space service,
  account service) refuses a diff before writing it with one check (`metadataTextProblem`: the name, then the shapes,
  then the budget over the fields); the projectors commit with the same budget function.
- **A3 — name-change display:** none. No synthetic "X changed their name" lines anywhere.
- **A4 — resource keys:** arbitrary and bounded, committed as reference rows the fold never
  interprets; a fixed hot-key set (`avatar`, `bg`, `icon`, `banner`) is the only thing that auto-transfers,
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

Older devices follow §C.10: they hold a node of a type they do not know as `UNSUPPORTED` (stored,
not chainable, judged again after an upgrade). Once B is known, an unknown `Reaction` body version is
opaque content (chainable, not rendered) and an unknown `Pin` body version is `UNSUPPORTED`, since the
room fold reads pins.

### Reuse for free

Both are ordinary room-DAG nodes, so they get storage, sync, relay backup, dedup, authorship
classification (`classifyMessageAuthorship`), the render policy (reactions and pins from
hidden authors hide with their other content), and per-account delivery tracking, unchanged.

### Projection & reads

Decoded payload fields are not queryable in SQL, so the engine (at ingest) and the reprojector
gain a `message_reactions` projection table: one row per (room, target, key, author) with the
winning op and node id; pins project into the same table under a reserved internal key, one row per (room, target)
across authors. The winner per (author, target, key) — per target for pins — is recomputed over the whole group — the
maximal nodes by
ancestry, node id breaking ties — so add/remove/add races converge identically everywhere and a
late-synced older node never overrides a newer one (I21). Aggregation read: for a page of messages, group by (target,
key) →
authors-with-ADD, **over renderable rows only** — the same render policy as the page read,
including `messages.authorization` for pins (R12). The GUI renders chips and the pinned list from it.

### Authorization

- **Standalone rooms.** Reactions: any ACTIVE member (render policy as for text). **Pins are
  admin-gated room acts validated by the room fold**: the fold already walks every node in
  canonical order (`Text` rides as a no-op); a `Pin` node is checked like `AddAdmin` —
  effective admin at position, not sealed by a demotion — and the fold writes the result to
  `messages.authorization` for `Pin` nodes. A hacked client's pin is stored, synced and never
  counted. The honest client refuses non-admin pins first, in the `MessagingService`
  refusal taxonomy.
- **With C1 (every room).** Reactions gate on the `REACT` bit through the per-bit render
  predicate (§C.2); pins on the `PIN` bit, checked by the room fold at position — admins hold
  every bit, and standalone rooms' `defaultBits` leave `PIN` out, so standalone pins stay
  admin-only. The honest client refuses with `NOT_PERMITTED`. A read-only member *sees*
  reactions and pins (READ grants the whole DAG) but cannot mint valid ones (B1).

### Decisions (B)

- **B1 — view-without-send:** READ grants whole-DAG access; minting nodes needs the matching
  bit. Forged sends are hidden by the render predicate (§C.2) and, for pins, by the fold.
- **B2 — explicit REMOVE:** state is derivable without counting duplicates.
- **B3 — no wire-level cap; a send debounce instead:** the send path holds a reaction or pin
  for a few seconds (a local config value) before appending, coalescing to the **net state
  change** against what is already published — an add un-clicked inside the window publishes
  nothing. The window flushes on navigation/exit. It lives in the GUI controller (I6); the core stays
  append-on-call.
- **B4 — pins are a validated node kind:** `Pin` is its own payload type, validated by the
  room fold (admin at position, demotion-seal subject; from C1 the `PIN` bit at position);
  reactions gate on `REACT` from C1.

---

## Module C — spaces

Redesigned in December 2026 (decisions **R1–R21**). The earlier design made the space the
authority over its rooms' content and needed a correlated substrate for it (space claims in a
DAG format v2, judged eras, named room tips, cross-DAG holds, genesis-less rooms, a separate
evaluator, a frontier probe). It is recorded under "Superseded shapes" so it is not re-derived.

### C.1 Core model — the space is policy, rooms are the authority

- **A space is an ordinary room** of type `SPACE_CONTROL`: the **control room**. It is never
  listed as a room in the GUI. The space id is the control room's id, derived from its
  `RoomCreated` genesis like every room's (self-certifying, room events.md §2). It runs the room
  fold with the room-tier extensions of §C.2 and the control vocabulary of §C.3: members (owner,
  admins, `INVITED`, `BANNED`), the join policy, the space archive, and admin-gated keyed state
  — the room catalog, the access map, per-room archive intent, metadata and (C2) roles.
- **Space rooms are ordinary rooms.** Each has its own `RoomCreated` genesis whose `spaceId`
  names the space (the field reserved in room events.md §10), its own fold, `room_members`,
  sync, render and serve. Nothing in a room's DAG references the control DAG for validity: the
  room fold judges every room event from the room's own DAG alone.
- **The link is two-sided.** A room belongs to space S iff its genesis names S, S's catalog
  lists it (`SpaceRoomLink`), the catalog's type matches the genesis type, and its owner is S's
  owner (§C.6). Anything else is a broken link: not shown under S, not joined by reconcilers.
  This is client policy over two current fold states, never a verdict.
- **Policy is compiled into room events.** The control state says who should be in which room
  with which bits; room events make it so. The acting admin's device writes them in the same
  action (§C.4); the **reconciler** on every device is the crash and concurrency backstop (§C.5). Users write their own
  joins and leaves, pre-authorized by room state an admin wrote
  earlier.
- **GLOBAL is untouched** and nothing references it. No cross-tier validation: the control and
  room folds ignore global bans (room sovereignty, room events.md §10).
- **Room types** come from the genesis and are immutable: `TEXT_CHANNEL` rooms of a space refuse
  call initiation, `VOICE_CHANNEL` rooms allow it (`DefaultCallService.roomTypes`); standalone
  rooms keep today's behavior.

### C.2 Room-tier extensions (every room)

These land in the room fold for every room. Standalone rooms get them too, with defaults that
keep today's behavior.

**Statuses:** `ACTIVE`, `REMOVED`, `INVITED`, `BANNED`. Every access reader keeps filtering on
`ACTIVE`; the `REMOVED` legs (bounded serve, render closure, ping contradiction) treat
`BANNED` alike, bounded by the row's `removal_node_id`. An `INVITED` or `BANNED` row without a boundary, and no row,
are never-member (the boundary rule is in room events.md §12).

**Access bits:** `READ = 1` (membership itself — an `ACTIVE` row), `WRITE = 2`, `REACT = 4`,
`PIN = 8`. An `ACTIVE` member's effective bits are `READ ∪ defaultBits ∪ extraBits`; admins
and the owner hold all bits; the room's `archived` setting masks `WRITE`/`REACT`/`PIN` for
everyone, admins and owner included. Voice rooms read `LISTEN ≡ READ`, `SPEAK ≡ WRITE` (I15).
Standalone defaults: `defaultBits = WRITE | REACT` (pins stay admin-only, Module B), join
policy closed, not archived.

**Bits are extensible (R15).** On the wire a bit set is a length-prefixed byte string (bit *i*
is bit *i* mod 8 of byte *i* / 8), bounded only by a protocol constant on its length (`MAX_ACCESS_BIT_BYTES`, 32 bytes —
shape, not an amount). A decoder accepts any length up to
the bound and never fails on a bit it does not know; the fold gives unknown bits no effect, and
signed nodes are stored as received. The `defaultBits` setting value is the same bytes in
lowercase hex. A new bit is added by assigning the next index and the node kinds it gates;
an older client still decodes everything and simply does not enforce the new bit until it
upgrades (receivers that know it hide what it gates; others show what they can render).
Storage keeps the known bits as an integer mask and the boundaries per bit index, so a new bit
needs no schema change beyond its reprojection.

**New and changed kinds** (`RoomEventPayload`; every admin-gated one is "effective admin at
position, not sealed", the existing gate):

| Kind                     | Carries                                                     | Fold effect                                                                                                                                                                                             |
|--------------------------|-------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `RoomCreated` (changed)  | + owner?, settings, bans                                    | New fields as extension tags (§C.10); stored genesis bytes still decode. The owner (default: the author) must be in the member list. In a control room the list holds the author only (others ignored). |
| `MemberAdd` (changed)    | + cause?                                                    | As today. Ignored in control rooms — joining a space is voluntary.                                                                                                                                      |
| `MemberRemove` (changed) | + cause?                                                    | As today; on an `INVITED` target it withdraws the invite.                                                                                                                                               |
| `AddAdmin`/`RemoveAdmin` | + cause?                                                    | As today.                                                                                                                                                                                               |
| `MemberInvite` (new)     | target, cause?                                              | Admin; target neither `ACTIVE` nor `BANNED` → `INVITED`.                                                                                                                                                |
| `MemberJoin` (new)       | nothing — the author joins                                  | Author `INVITED` at position, or join policy open at position; author not `BANNED` → `ACTIVE` `MEMBER`.                                                                                                 |
| `MemberBan` (new)        | target, cause?                                              | Admin; the owner is unbannable → `BANNED`. Banning an `ACTIVE` member makes the ban node its `READ` boundary; any other target keeps the boundary it has (none for a never-member).                     |
| `MemberUnban` (new)      | target, cause?                                              | Admin; `BANNED` → `REMOVED`, the boundary kept; a row without a boundary is dropped.                                                                                                                    |
| `SetAccess` (new)        | target, extraBits, cause?                                   | Admin; target `ACTIVE`; sets the member's `extraBits` (absolute).                                                                                                                                       |
| `SettingSet` (new)       | key, value? (at most `SettingKeys.MAX_VALUE_BYTES`), cause? | Admin; registered keys `defaultBits`, `joinPolicy` (open / closed), `archived`. In a control room `archived` is owner-only and masks nothing (the space archive, §C.6).                                 |

`cause` is the control-room node an admin's room event executes. The room fold never reads it;
reconcilers do (§C.5).

**Concurrent narrowing beats widening (R3).** An *access key* is (target, bit) for members —
`READ` being membership — and each room setting (`defaultBits` per bit, `joinPolicy`,
`archived`). A change is *narrowing* on a key if it removes access there relative to the state
at its position, *widening* otherwise. A widening is void if an applied narrowing on the same
key is concurrent with it (neither is an ancestor of the other). A join also depends on what
authorized it: it is void if concurrent with an applied removal or ban of the joiner, a
withdrawal of the invite it used, or a close of the join policy it relied on. Sequential
changes apply in canonical order as today. Narrowings are carried through the existing
restart-to-fixpoint loop like seals; a narrowing voided by a demotion seal voids nothing. This
one rule replaces the earlier join-close, invite-withdrawal and ban seals, and it makes a
stale admin's re-widening lose against a revocation it had not seen — standalone rooms gain
it too (a stale re-add racing a removal). The demotion seal is unchanged.

A self-leave or a ban that changes nothing (the account is not a member, or already out or banned) is still a
narrowing and still voids a concurrent add, invite or join of that account. This is deliberate: the person declined (a
leave), or the ban should win (a ban); the account is brought back by a later, sequential add or invite. An
attempt to remove or ban the room's owner changes nothing either, and likewise voids a concurrent handover to that
account (§C.6).

**Render predicate — per bit, by closure (R4).** Each node kind requires a bit: `Text` →
`WRITE`, `Call` → `READ` (I15), `Reaction` → `REACT`; a `Pin` is judged positionally by the fold (Module B, R12). A node
m by author a renders iff

- a holds the bit now (an `ACTIVE` row whose effective bits include it), or
- a has a boundary for that bit and m is in the boundary's ancestor closure.

The boundary for (a, bit) is the node at which a last went from holding the bit to not holding
it, in canonical order: the removal or ban node for `READ` (today's `removal_node_id`); the
`SetAccess`, `defaultBits`, `archived` or removal node for the others. A re-grant clears the
boundary, so everything renders again — accepted, like a re-add. Never held → no boundary →
hidden. What a revocation means: the author's messages it had seen stay; later, backdated and
concurrent-unseen ones hide. It is the existing removal rule, one bit at a time: one recursive
CTE over `message_parents`, the `READ` boundaries from `room_members` unioned with the bit
boundaries, the required bit picked by a `CASE` on the payload type. The serve gate is
unchanged: `ACTIVE` full, `REMOVED` / `BANNED` bounded by the boundary, `INVITED` or no row
never-member.

### C.3 Control-room vocabulary

Space-only kinds, ignored (stored, no effect) outside control rooms. All are admin-gated and
per-key last-writer-wins in canonical order (S7); a null value deletes the key. The concurrency
rule of §C.2 applies to the access-shaped ones: each (room, role, bit) of the access map and
each room's archive intent — so a stale admin cannot re-widen policy either.

| Kind                   | Carries                                    | Fold effect                                                                 |
|------------------------|--------------------------------------------|-----------------------------------------------------------------------------|
| `SpaceMetadataSet`     | text entries, media entries (diff)         | fold-opaque (name, avatar, …)                                               |
| `SpaceRoomLink`        | roomId, room type                          | catalog entry; a link is permanent (archive is the strongest act on a room) |
| `SpaceRoomAccessSet`   | roomId, roleId, bits                       | one access-map key; the default role or a live custom role                  |
| `SpaceRoomSettingSet`  | roomId, key (`archived`), value?           | the room's archive intent                                                   |
| `SpaceRoomMetadataSet` | roomId, text entries, media entries (diff) | fold-opaque (name, category, order, tags, …); GUI keys: `category`, `order` |
| role kinds (C2)        | §C.7                                       |                                                                             |

The space's own settings are the control room's `SettingSet` keys: `joinPolicy` (open / closed,
closed by default) and `archived` (owner-only). The **default role**'s id is derived,
`uuidFromHash("YapYapDefaultRoleV1" || spaceId)` (I28); every `ACTIVE` member holds it
implicitly. The control room carries no content: the fold gives everyone in it, members, admins and the owner, `READ`
only, so
send, react, pin and typing are refused there as lacking the bit (`NotPermitted`) like in any room; structural
authority comes from `effectiveAdmin` and the owner, not from bits. The GUI never lists it. `SpaceService` writes only
control-room events and then runs a
reconcile pass; the room events they imply are the reconciler's.

The catalog lives in the control room because discovery needs it: a device must learn which
rooms exist before it holds any of them.

### C.4 Compiling policy into rooms

**Desired state** — a pure function of the control fold state. For each linked room R and
account a:

- a `BANNED` in the space → `BANNED` in R;
- a an `ACTIVE` admin or the owner → `ACTIVE` room admin (the owner slot comes from the
  genesis, §C.6);
- a `ACTIVE` with `READ` on R through the default role or an assigned role → `ACTIVE`, with
  `extraBits` = the union of a's assigned roles' bits on R (C2; none in C1);
- a `INVITED` and the default role has `READ` on R → `INVITED` in R;
- otherwise not a member.

R's settings: `defaultBits` = the default role's bits on R (without `READ`); `joinPolicy` open
iff the space is open and the default role has `READ` on R; `archived` = R's archive intent
or the space archive.

**Admin actions write the control room first, then the rooms (R5)** — widening and narrowing
alike: invite (then the space offer), withdraw, kick, ban and unban, grant and revoke admin,
access-map changes, role assignments (C2), join policy, archives. Each room event carries the
control node as its `cause`. A crash in between leaves rooms behind the control state, and the
reconciler finishes the action — it never rolls back. Other admins online finish it too, so
they never fight the acting admin. The window in which a narrowed account keeps access is the
gap between the two writes.

**Creating a room** is the one inverse order, because the id comes from the genesis: the room's
`RoomCreated` (members, settings and bans all read from the desired state of the new room,
`SpaceDesiredState.desiredNewRoom`; members = the desired members, the rest by `MemberAdd` past
`MAX_ROOM_CREATED_MEMBERS`; owner = the space owner; `spaceId`; the settings; **bans = the
space's current ban list**, R8), then `SpaceRoomLink` in the control room, then `AddAdmin` for
the space admins and invites for the `INVITED`. A room not yet linked is invisible.

**User actions, pre-authorized by room state:**

- **Accepting an invite** (closed space): `MemberJoin` in the control room, chained on the
  control invite, then `MemberJoin` in every room holding a room invite for the user, each
  chained on its invite.
- **Joining an open space:** `MemberJoin` in the control room, then in every open room, chained
  on the offer's tips.
- **Leaving:** `MemberRemove(self)` in the control room (the owner's is the handover), then a
  self-leave in every space room.
- **No single-room leave (R9).** Membership follows the space's rules, as in Discord; the GUI
  offers mute and hide.

The control-room write comes first in every case, so after a crash the reconciler knows from
the directory what is left to do.

**Discovery follows the existing room rules (R10).** An admin's `MemberAdd` is broadcast, and the
adder's devices push the target the room's history (`RoomHistoryPush`); the target's orphan gap
rows, which name the author as candidate, are the backup. A joiner's own `MemberJoin` is an orphan stored without the
inbound pipeline, so the joiner asks for its
missing parents through the ordinary frontier sync: `RoomEventProjector.publishMemberJoin` pushes the join to the
candidates (the offer's and the room's `ACTIVE` members, minus the local account, as `SpaceJoins.candidates` computes
them, at most `MAX_WIRE_ID_LIST`) and announces it on `publishedJoins`; the sync coordinator collects that flow and
calls
`requestFrontierSync` with the same candidates: rows with the normal sync grace, the backup to the history push. Every
join is one self-contained path, so no caller files sync rows by convention. Once members have folded the add or join,
their pings carry the room's
frontier (the frontier filter reads `room_members`). No probe and no new sync verb.

### C.5 The reconciler

One per device (`SpaceReconciler`). It runs at boot and on every control-room or space-room
commit, compares the desired state with the room folds, and writes only what its own account
may author:

- **as a member:** joins where it should be a member (or holds a room invite) and is not, using
  the parents from the stored offer — at most one outstanding `MemberJoin` per room, so a refused join is never
  retried in a loop (`SpaceJoins.status` answers `JOINED`, `OUTSTANDING`, `BANNED` or `NONE` for every join decision,
  the reconciler's and the service's). A join is outstanding while it is newer than the account's last removal and
  either still an
  orphan or the room's chainable frontier holds only the account's own nodes; a join the fold ignored (closed policy,
  withdrawn invite) stops blocking once a node from anyone else arrives, so a fresh offer or invite is joined; leaves
  every space room once it is no longer `ACTIVE` in the space; and, as the owner of a linked room while not the
  space owner, hands the room over: `MemberRemove(self, successor = space owner)`, backing up the same-action
  handover of §C.6 (skipped while the space owner is banned in that room, where the fold would ignore it; if the
  account is still a space member, the new owner's reconciler re-adds it as an ordinary member). Anything else waits
  for an admin.
- **as an admin:** every correction — adds, removes, invites, withdrawals, bans, unbans,
  `SetAccess`, settings, `AddAdmin` / `RemoveAdmin` — in the rooms where it is a room admin.

**Offers.** A stored offer goes once every offered room has the account's join, bans it, or is unlinked in a control
view that has reached the offer's (all the offer's control parents held); a room missing from the catalog before that
keeps the offer, which expires by its lifetime. Passes of one space never overlap, whoever calls `reconcile`.

**Stale views.** Every room event the reconciler writes cites as `cause` the newest node of its local
control-room frontier (the control view the correction was computed from). Before correcting a key in a room, it
checks the `cause` of the room's latest applied change on that key. If the device does not hold that control node, its
control view is behind: it holds the correction back for at most `staleCauseWait` (a local mechanic,
`OrchestratorConfig`, 5 min default, counted from when the device first saw the node missing). It does not request the
node: a cause is an unauthenticated claim, and fetching what it names would let a forged cause mint sync rows. A cited
control node arrives the normal way (control-room pushes, ping frontiers). A cause can only delay a correction and
never authorize one; a cause the device holds never holds anything back.

**Duplicates.** The device that authored the control node corrects at once; other admins wait
`reconcileGrace` (a local mechanic, `OrchestratorConfig`, 30 s default) before correcting
someone else's action. Duplicates are harmless anyway: a duplicate add is ignored and
concurrent changes in the same direction agree.

**Convergence.** Honest devices holding the same control state compute the same desired state;
the concurrency rule makes narrowings stick against stale widenings; so once everyone has
synced, every room matches the control state. A rogue admin can make room state flap — that is
legitimate authority used badly, and the remedy is the usual one: demote or ban them, and the
reconcilers strip their room admin rights.

### C.6 Ownership, archive and lifecycle

- **Ownership.** The space owner is the control room's owner slot. Every space room is created
  with the space owner as its owner (R7), so every room keeps an irrevocable repair path after
  mutual destruction between admins.
- **Handover.** Leaving the space as owner writes, in one action, the control room's `MemberRemove(self, successor)`
  (the room tier's shape: successor `ACTIVE` in the space, first in canonical order wins) and then a room-level
  `MemberRemove(self, successor)` in every space room the owner owns, citing the control node as `cause`. In an
  ordinary room the successor need not be in the room: only not banned there. The handover makes it the room's `ACTIVE`
  owner (its admission recorded at the handover node, authorised by the old owner), and the old owner is removed. That
  activation widens the successor's membership, so a concurrent removal or ban of the successor voids it and the whole
  handover is ignored (the old owner stays owner). The control room keeps its rule: the successor must be `ACTIVE`.
  The reconciler is the backup (§C.5): the old owner's device hands over any linked room it still owns, and if it is
  still a space member the new owner's reconciler adds it back as an ordinary member. The link rule is unchanged: a
  room whose owner is a former owner still counts as linked until its own handover.
  The GUI shows the handover as in progress ("keep YapYap open") until every handover node (control and each room) has
  a push ACK from at least one other account; relay deposits are not observable, but one other account holding a node
  is enough, since pings and sync spread it from there. The pending state is memory only: after a restart the durable
  outbox resends and the indicator stays off.
- **Space archive — owner only, reversible.** The control room's `archived` setting. The
  reconcilers set `archived` on every room; unarchiving restores each room's own intent. Until a reconciler
  pass has written it, a room's access bits (and so core send, react and pin) are unmasked, while
  `RoomDetails.archived` is already true (own or space) for the GUI: a short window, accepted.
  Structural management stays live (the control room's archive masks nothing): admins can still
  invite readers, kick, ban and edit, the owner can still hand over, and members can always
  leave.
- **Room archive** — admin, through the room's archive intent in the catalog.
- **Creation:** any account creates a space and owns it; no account-status gate (a genuine
  pre-ban creation synced late must verify), so ghost spaces are the same bounded residual as
  ghost rooms. Even the first members join voluntarily.
- **Lost owner, accepted.** An owner who loses every device without a recovery code leaves a
  space that can never be archived or unarchived again (and, mid-handover, rooms still owned by
  them); admins keep running everything else.
- **No deletion.** Every member holds the bytes, so archive is the strongest act. A local
  "forget this space" is a later GUI item.

### C.7 Roles (C2)

**Level 1 — structural (fixed vocabulary): OWNER / ADMIN / MEMBER**, in the control room's
fold. Admins manage members, bans, roles, the catalog, access maps, settings and metadata; they
are room admins everywhere and read and write everything. This is the only level where
authority exists, so it is the only place demotion seals and duels run.

**Level 2 — roles (arbitrary, access only).** A role is an id with display metadata; per room
it grants bits on the access map. Effective bits are the union over held roles plus the default
role — no deny, no ordering. A role holder never authors an authority event. Roles reach the
rooms only through the desired state: a room's `defaultBits` (the default role) and members'
`extraBits` (assigned roles).

**The default role** is created implicitly with the space (derived id), held by every `ACTIVE`
member, never assigned, unassigned or deleted. Its name and metadata are editable, and its bits
are edited like any role's with `SpaceRoomAccessSet(room, defaultRoleId, bits)`. There is no
"switch the default role" event.

| Event                              | Fold effect                                                            |
|------------------------------------|------------------------------------------------------------------------|
| `RoleCreated(roleId, metadata)`    | the role exists; `roleId` random, never reused                         |
| `RoleMetadataSet(roleId, entries)` | none — fold-opaque (name, colour, order, hoist)                        |
| `RoleAssign(account, roleId)`      | assigned, iff the account is `ACTIVE` and the role exists at position  |
| `RoleUnassign(account, roleId)`    | removed                                                                |
| `RoleDeleted(roleId)`              | final: drops its assignments and map entries; later references ignored |

Each (account, role) assignment is an access key under the concurrency rule: an unassign
concurrent with an assign wins. `MemberRemove` / `MemberBan` clear assignments; a re-joined
member starts with the default role only.

**No See gate in the core.** Membership is the gate: a member whose roles give no `READ` on a room is not `ACTIVE` in
it, so any other bit it holds there does nothing. A held role's `WRITE` without `READ` counts only when another held
role (or the default role) reads the room, which the union model allows. The bits beyond `READ` (`WRITE`, `REACT`,
`PIN`) are the public set `AccessBit.GRANTABLE`; the fold's default and extra bits, the desired state and the GUI all
use it. The GUI greys those toggles while See is off and clears them when See is turned off (role editor and create-room
dialog) as a UX rule, not a core rule.

**Visibility is not a wire bit.** A hidden-roles list lives in the room's fold-opaque metadata;
the catalog syncs to every space member, so hiding is GUI politeness and `READ` is the real
confidentiality boundary.

### C.8 Invites, offers and joins

- **Joining is always voluntary (S4).** An account becomes a member only by authoring its own
  `MemberJoin`.
- **Closed spaces** (the default): an admin publishes `MemberInvite(target)` in the control room,
  then a room `MemberInvite` in every room the default role can read, then sends the target a **space offer** (I12)
  carrying the control join's parents (the invite included), each room's
  join parents (its room invite included), the candidates (the inviter and the `ACTIVE` admins)
  and the space name as an unverified hint. Inviting an account
  already invited writes nothing: it only sends the offer again (the GUI's Resend offer).
- **Open spaces:** any member sends the offer — the control frontier and the frontiers of the
  rooms the default role can read (every member reads all of them), plus candidates.
- **Accepting** is §C.4's user action. The joins are orphans pushed to the offer's candidates; their missing parents are
  asked of the same candidates (at most `MAX_WIRE_ID_LIST` of them) through the generic frontier sync (normal grace, no
  join-specific verb). The offer stays
  in `space_offers` until
  every join is written or it expires. Accepting again while the local join is outstanding (a `MemberJoin` newer than
  the account's last removal and still outstanding, see §C.5) writes nothing.
- **The history is pushed.** When a fold makes an account `ACTIVE` in the control room or in any room, the devices of
  the accounts that authorised it (the inviters; the adder of a `MemberAdd`; the owner, for an open join) push it the
  room's nodes in the admitting node's ancestor closure (the fold records that node and the authorisers on the member),
  newest `OrchestratorConfig.historyPushMax`
  of them, oldest first in canonical order (`RoomHistoryPush`, docs/modules/room events.md §6). One path for every room and
  trigger: the joins' own frontier-sync rows keep the usual sync grace and are only the backup.
- **No invite key.** The invite names its target, so nobody else can use it; single use follows
  from the binding.
- **Withdrawing:** the control `MemberRemove` on the `INVITED` account, then the room ones. A
  join racing a withdrawal it had not seen is void (§C.2).
- **Old templates:** a join chained on tips from before a close is concurrent with the close
  and void, also after a re-open — the joiner needs a fresh offer. An ancient template to a
  space that never closed adds one old tip, merged by the next append.
- Standalone rooms keep their forced `MemberAdd`; the fold supports invites there, the GUI does
  not use them yet.

### C.9 Threat pass — a hacked client

The attacker signs anything with their own keys, picks any parents (backdating), withholds
anything and colludes with other compromised accounts. DoS is out of scope. The two goals
checked: **writing without access** with the result visible, and **reading without access**.

**What holds:**

- **Writing without the bit is hidden at render** (§C.2): never held → hidden; written after
  the revocation, backdated or concurrent-unseen → outside the boundary's closure → hidden.
  The node is stored and verified like any other; every render path (the eight render queries,
  previews, notifications) uses the same predicate, each with its own negative test.
- **Self-granting is impossible:** every membership, access, invite and setting change is
  admin-gated at position; a self-join gets `defaultBits` only, and only through a room invite
  addressed to the joiner or an open join policy. A demoted admin's backdated acts die by the
  demotion seal.
- **Reading needs an honest server:** only an honest member's device serves a room, and only to
  accounts its own fold lists as members. Fan-out, pings and relays carry ciphertext to the
  member list only.

**Closed by the design** (each found in the pass, each now a rule above):

1. A stale admin re-adding a removed member → concurrent narrowing beats widening (§C.2).
2. A crash mid-action → control first, the reconciler finishes; the `cause` check stops stale
   reconcilers from fighting (§C.4, §C.5).
3. A banned account joining a room created after the ban → room bans, carried in the genesis (§C.4).
4. Backdated writes in an archived room → the archive node is a boundary (§C.2).
5. A rogue admin owning a room forever → a room counts as linked only while the space owner
   owns it (§C.1).
6. A render path showing never-granted writes → "no boundary → hidden", stated and tested.

**Accepted residuals:**

- A re-grant reveals what the author wrote while revoked (also after several revoke/re-grant
  rounds).
- The concurrent window: genuine messages the revoker had not seen hide until a re-grant.
- An `INVITED` account can read the rooms it was invited to before joining the space (a
  modified client skips the control join); an admin invited them, and the admin reconciler
  removes them later.
- A kicked member of an open space can rejoin; only a ban makes removal stick.
- Metadata: room tips travel in invites and offers; the catalog and the default role's rooms
  are visible to invitees.
- A rogue admin acting while still an admin is legitimate authority; once demoted, the seals
  apply.
- A handover lost with the device: the owner's device is lost before any other account has received the handover nodes
  (§C.6). The former owner keeps owner power in the rooms not yet handed over, and those rooms stay linked through the
  ownership history until a handover reaches them.

### C.10 Forward compatibility — what a later version may add

Rules that keep an older device working when a newer one writes something it cannot read, and
keep it from building on anything a newer device would reject (R16–R20). They apply to every
DAG — GLOBAL, standalone rooms, control rooms and space rooms alike.

**Three outcomes for a node an older device cannot fully read.** The frame, header and signature
are fixed by the layout and always readable; only the body can be new. If even the frame does not
parse, there is no node to store, and the packet is refused with `DECODE_FAILED` as today.

1. **Content the fold never reads stays chainable (R17).** `Text`, `Call` and `Reaction` nodes
   with a body version this device does not know are stored as `Opaque`
   (`decode_state = 'UNREADABLE'`), `VERIFIED` on the frame and signature, and chainable — as
   `Text` already is. The rule that makes this safe: **a content node's body never decides its
   verdict.** A device that cannot parse a content body stores it `UNREADABLE`, never `REJECTED`,
   so an old device chaining on it can never chain on something a newer device rejects. `Text`
   shows as a message from a newer version; `Call` and `Reaction` do not render until readable.
2. **Anything the fold may read is `UNSUPPORTED` (R16).** An event node (`GLOBAL_EVENT`,
   `ROOM_EVENT`) whose kind or body version is unknown, a `Pin` with an unknown body version, and a
   node of an unknown type (the device cannot tell whether the fold reads it) get the new verdict
   `UNSUPPORTED`, with `decode_state = 'UNREADABLE'`:
    - judged on its readable header and signature first: a forgery stays `REJECTED` and an unknown author
      `PENDING`, only an authentic node is `UNSUPPORTED`. Fold relevance is per DAG: a `GLOBAL_EVENT` is read
      only in GLOBAL and a `ROOM_EVENT` only in a room, so an unreadable event in the other DAG is judged like
      its readable twin;
    - stored, advertised and served like any node (store-don't-drop);
    - never folded and never chainable: the frontier skips it and everything built on it stays
      incomplete on this device, exactly like the children of a `PENDING` node — no gap rows, since
      nothing is missing;
    - not sticky: when an upgrade adds the decoder, the engine's boot sweep (`reverifyAllUnsupported`, next
      to the PENDING sweep) judges a room node again as `VERIFIED`, `PENDING` or `REJECTED`, and the existing
      up-cascade releases what was built on it; GLOBAL's fold re-reads every node anyway.

   The cost, accepted: an old device stops seeing what was built on such a node until it upgrades —
   those are consequences of a node it cannot interpret. It can still post: its messages chain on
   what it can judge, and newer devices merge them. The GUI shows "this room has content from a newer
   version" for a room holding `UNSUPPORTED` nodes. A member writing junk under an unknown kind gets
   a dead branch on every device, like a `REJECTED` one (and only when the signature holds: a forgery
   under an unknown kind is `REJECTED`).
3. **`REJECTED` stays for proven forgery and for malformed bytes of a kind and version this device
   knows.** It remains sticky.

This supersedes message-storage.md §2's rule that unreadable event bodies and unknown `CALL` body
versions are refused with `DECODE_FAILED`, and the global and room engines' `REJECTED` for
undecodable events: an event the device cannot interpret is never folded, so it cannot change
identity or membership state silently, and it is kept for later instead of lost.

**New fields go in an extension block (R18).** Every event body (global and room) and the space
offer end in a `WireExtensions` block: tagged fields, kept and ignored when unknown, canonical so
signatures survive. An empty block is not written, and a body that ends where the block would start
reads as empty, so stored nodes and devices one version behind still read every event without tags;
a present block holds at least one entry (one encoding per value). R2's new fields (`cause`, and `RoomCreated`'s
owner, settings and bans) are tags. A later field is a new tag, never a new position.

**Unknown values inside known fields (R19).**

- **Room type:** an unknown wire value decodes to the local-only `RoomType.UNSUPPORTED` instead of failing (the
  node keeps its bytes, so nothing is lost; never written). The room folds normally; the GUI hides it with an
  "update to open" marker; calls are refused there. The
  same for the type in `SpaceRoomLink`.
- **Settings:** unknown keys are ignored (already). An unknown *value* of a known key takes the
  narrowest meaning: `joinPolicy` → closed; `archived` → archived; an unparseable `defaultBits` → no
  bits. An old device never grants more than a newer one intends.
- **Access bits:** R15.
- **Relation value** (`RelationSet`, friends.md §4.1): an unknown value decodes to the local-only
  `RelationValue.UNSUPPORTED` and the node is judged `UNSUPPORTED`, like an unknown event kind: no relation value has
  a narrowest meaning in every state (none can unblock).
- **Metadata:** keys are free-form and `MediaRef` keeps `unknownExtensions`, so new metadata needs
  neither a new kind nor a new body version.
- **Space offer:** an unknown offer type is ignored; offers are push-only, so dropping one costs
  nothing.

**Limits decoding cannot solve (R20), recorded:**

- A new bit should gate a new node kind or feature, which old devices cannot render anyway. A bit
  that restricts an existing kind (say, no links in `Text`) is not enforced by old devices until
  they upgrade.
- Changing how a *known* kind folds makes devices on different versions compute different state.
  Such a change needs every device upgraded — later, a "minimum protocol" network setting; nothing
  is built for it now.

### Superseded shapes (recorded so they are not re-derived)

- **The correlated design** (the third and fourth review rounds and the first implementation
  round, December 2026): space-room nodes claimed a control-room frontier in a DAG format v2
  header; content was judged by its era against the control fold; narrowing revocations named
  room tips; space rooms were genesis-less and declared from the control room; a separate
  evaluator wrote access rows and per-message authorization; discovery pinged a room's readers
  for frontiers. Superseded because every piece was an exception to existing machinery: a
  second ordering across DAGs, holds that crossed rooms, a structural-rule exception for
  rootless rooms, a fold that was not the room fold, and a probe because access derived from the
  catalog sent no node to the new reader. Making rooms the authority puts every judgment back
  inside one DAG.
- **Treating GLOBAL as the control room** — global admins hold no rooms, cannot relate rooms to
  the global tier, and a broadcast removal would leak which rooms and spaces a member occupied.
- **The uncorrelated two-level design** (room-local grants with a courtesy fan-out of kicks) was
  once rejected for three reasons; the current design answers each: reconciliation compares
  states instead of replaying fire-and-forget messages, so a crash cannot leave a partial kick;
  write authorization is judged against room state only; and boundaries are the room's own
  events.
- **Waiting for an admin for every room change** — self-joins pre-authorized by room invites and
  open join policies remove the wait; only cleanup after cheating waits for an admin.
- **Narrowing rooms first, control last** (so rooms are never wider than the control state) —
  other admins' reconcilers would see the narrowed room before the control event and widen it
  back. Control first with the `cause` check has no such race.
- **One DAG per space, channels as tags** — trivial positional judgment, but every member would
  hold every channel's nodes; confidentiality would need redactable signed nodes and would
  still leak metadata.
- **The Discord permission lattice** — `ServerPermission` enum, roles as permission bundles,
  ALLOW/DENY triples. Superseded by the two-level split: below the structural level there is no
  authority to duel over.
- **Whole-state `RoomUpdated` / `SpaceUpdated`** — superseded by per-key diffs: concurrent admin
  edits no longer drop each other.
- **The space id as the invite** and **invite keys** — superseded by `MemberInvite(target)` and
  the offer; a key checked outside the DAG cannot tell a stale key plus a backdated join from a
  genuine pre-close join.
- **Forced `MemberAdd` into a space** — joining is voluntary.
- **A permanent, non-reversible archive ("freeze")** — guarantees almost nothing (every member
  holds the bytes); left out.
- **Admins archiving the space** — an admin could freeze a space the owner cannot reach to undo;
  owner-only with the lost-owner residual accepted.
- **A switchable default-role pointer** — editing the default role's bits does everything a
  switch would.
- **Kicks without bans in open spaces** — a kicked member re-joins at once; the ban makes
  removal stick.
- **Leaving a single space room** — the reconciler would rejoin it; mute and hide instead.

### Decisions (S) — review rounds before the redesign

Kept where they still hold; the rest are marked.

- **S1, S2, S3, S6, S8** — the correlated substrate, the seal-kernel extraction, the
  cross-DAG ban seal, genesis-less rooms and space-evaluator authorization: *superseded by
  R1–R4, R12–R13.*
- **S4 — joining is voluntary:** closed spaces by `MemberInvite` → `INVITED` → the target's own
  `MemberJoin`; open spaces by any member's offer. No invite keys; client-side TTLs are UX.
- **S5 — vocabulary:** spaces and rooms everywhere; Discord is only a comparison.
- **S7 — configuration as per-key diffs;** fold-touching settings and fold-opaque metadata are
  separate events.
- **S9 — roles:** access-only, union of bits, a fixed default role edited like any role.
- **S10 — archive, not deletion:** `archived` masks `WRITE`/`REACT`/`PIN`; reversible.
- **S11 — space lifecycle:** anyone creates a space and owns it; ownership passes only by the
  handover; the space archive is owner-only and reversible with structural management live; no
  permanent freeze; the lost-owner residual is accepted; no deletion.

### Decisions (R) — redesign round (December 2026)

- **R1 — the space is policy, rooms are the authority:** the control room and space rooms are
  ordinary rooms running the room fold; a room belongs to a space by a two-sided link (genesis
  `spaceId` + catalog `SpaceRoomLink`, matching type, owner = space owner).
- **R2 — room-tier extensions for every room:** statuses `INVITED` / `BANNED`; access bits with
  `defaultBits` / `extraBits` / `archived`; the kinds `MemberInvite`, `MemberJoin`,
  `MemberBan`, `MemberUnban`, `SetAccess`, `SettingSet`; `RoomCreated` gains owner, settings and
  bans, and the admin kinds an optional `cause`, all as extension tags (R18).
- **R3 — concurrent narrowing beats widening,** per access key, joins included through what
  authorized them; carried through the fixpoint loop.
- **R4 — the render predicate is per bit, by closure:** hold the bit now, or be inside the
  boundary's ancestor closure; never held → hidden; the archive node is a boundary; a re-grant
  reveals.
- **R5 — action order:** control first, then rooms (a room's creation: its genesis, then the
  link); room events carry the control node as `cause`.
- **R6 — a reconciler on every device,** scoped by authority (members: own joins and leaves;
  admins: everything); the `cause` check holds back stale views; non-authors wait
  `reconcileGrace`.
- **R7 — the space owner owns every space room;** the handover writes the room handovers in the same action, the old
  owner's reconciler backs it up; a pending handover keeps the link.
- **R8 — new rooms inherit the space ban list** in their genesis.
- **R9 — no single-room leave.**
- **R10 — discovery by the existing room rules;** no probe.
- **R11 — the space offer carries per-room join parents** (room invites included for closed
  spaces) as well as the control join's.
- **R12 — pins stay fold-judged:** the room fold checks the `PIN` bit at position;
  `messages.authorization` holds pin validity only, `VALID` / `INVALID` (no `UNRESOLVED` — an
  unjudged pin is `NULL` and does not count).
- **R13 — one room-shaped fold:** the control room's keyed state is part of the room fold's
  output for `SPACE_CONTROL` rooms; the room projector handles every room, control rooms
  included. The global fold stays its own; no seal-kernel extraction is needed.
- **R14 — schema:** `room_members.access_bits` (effective bits) and `cause_node_id`;
  `room_access_boundaries(room, account, bit, node)` for the non-`READ` bits; `rooms` gains
  `default_bits`, `join_policy`, `archived`, `settings_cause_node_id`; the catalog projection
  `space_rooms` and `space_room_access`; `space_offers`. The legacy `spaces` placeholder table
  and the `rooms.space_id` foreign key to it are dropped — `space_id` is the genesis claim,
  checked at read by the link rule.
- **R15 — extensible access bits:** a length-prefixed bit string on the wire, any length up to
  `MAX_ACCESS_BIT_BYTES` accepted, unknown bits decoded and ignored; `defaultBits` as hex.
- **R16 — the `UNSUPPORTED` verdict:** a node the fold may read but this device cannot (unknown
  event kind or body version, unknown `Pin` body version, unknown node type) is stored, never
  folded, never chainable, and judged again after an upgrade. Every DAG, GLOBAL included. A forgery
  among them stays `REJECTED` and an unknown author `PENDING`; relevance is per DAG.
- **R17 — content bodies never decide a verdict:** `Text`, `Call` and `Reaction` with unknown body
  versions are `Opaque`, `VERIFIED` and chainable; only `Text` renders a placeholder.
- **R18 — every event body and the space offer end in a `WireExtensions` block;** new fields are
  tags. An empty block is not written; bodies without one read as empty.
- **R19 — unknown values inside known fields** decode to a local-only `UNSUPPORTED` (room types) or take the
  narrowest meaning (setting values).
- **R20 — recorded limits:** new bits gate new kinds; changing how a known kind folds needs every
  device upgraded.
- **R21 — the forward-compatibility rules land first,** before A and B: A adds a global event kind
  and B adds node types, and both would otherwise freeze rooms on devices one version behind.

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
  control room for a space, its rooms and its roles). The scope room is part of the row identity (primary key
  `(subject_kind, subject_id, scope_room_id, key)`), and every read and whole-replace names the scope, so one
  scope's writers cannot overwrite or shadow another's rows for the same subject id. The serve-gate leg is one rule:
  serve a file in
  `media_refs` with scope R to an ACTIVE member of R. Push targets are R's ACTIVE members.
  Request candidates: the subject account first for account media, then every ACTIVE member
  of R — in a healthy network every member holds hot media. The pull leg applies the same rule from the
  other side: a device pulls a hot ref only when R is GLOBAL or the local account is ACTIVE in R.
- **I3 — the text budget** (2 KiB default) is `OrchestratorConfig.metadataBudgetBytes`, exposed
  as a `FieldSource.NETWORK` setting.
- **I4 — media transfers reuse the file coordinator:** the pull leg is a new input of
  `DefaultFilePullCoordinator` (a `media_refs` change flow plus its boot sweep, calling the
  existing automatic-pull path after the size/MIME check); the push leg is one shared helper
  the global and the room projectors call after their publish commit (the room projector for
  control rooms).
- **I5 — `YYR2` placeholder name:** the short form of the account id until the first GLOBAL
  fold commit.
- **I6 — the reaction/pin debounce lives in the GUI controller** (composeApp); core
  `react` / `pin` append on every call.
- **I7 — DAG format v2:** *Superseded by the redesign (R1–R15).* No header change; the format stays v1.
- **I8 — claims on event kinds:** *Superseded by the redesign (R1–R15).*
- **I9 — no pre-sync before a revocation:** *Superseded by the redesign (R1–R15).* Revocations are ordinary room events;
  no
  revoker names anything it has not synced.
- **I10 — named tips:** *Superseded by the redesign (R1–R15).*
- **I11 — one generic fixpoint driver:** *Superseded by the redesign (R1–R15).* One room-shaped fold remains (R13); the
  global and room drivers stay as they are.
- **I12 — invites travel as a space offer:** a third message payload family,
  `MessagePayloadFamily.SPACE_OFFER(3)` (a sibling of `DAG` and `SYNC`; the name avoids the
  bootstrap `INVITE` kind), with its own type byte. It carries the space id, the control join's
  parents (for a closed space including the control `MemberInvite` node), each room's join
  parents (R11; room invites included for a closed space), the candidate accounts and a display
  hint. Push-only and point-to-point, relayed like any message; a lost offer is re-sent by the
  inviter. The receiver keeps it in a device-local `space_offers` inbox keyed by (space,
  inviter), which backs the pending-invite list, the reconciler's join parents (§C.5) and its
  TTL — a network setting (`spaceOfferLifetime`, 2 days default), so every member expires
  offers alike. The offer is stored before its packet is ACKed (the router calls the inbox synchronously; an inbox
  not started yet defers, a node without a runtime declines), is untagged in the outbox (no delivery report),
  and the inbox keeps at most `OrchestratorConfig.maxSpaceOffersPerInviter` offers per inviter and `maxSpaceOffersTotal`
  in all (device-local config, default 8 and 64; oldest evicted); an offer for a space already
  joined here is dropped. Invite nodes themselves are never pushed to the invitee.
- **I13 — the offer's display hint is unverified** until the join lands: the space name only (media cannot be fetched
  before the invitee is ACTIVE in the control room).
- **I14 — `RoomMemberStatus` gains `INVITED` and `BANNED`** in every room (R2). Every access
  reader filters on `ACTIVE`; the `REMOVED` legs treat `BANNED` alike, with the ban node as the
  boundary.
- **I15 — voice rooms:** `Call` nodes require `READ` (listening means writing a `Call`
  JOINED node); `SPEAK` gates sending audio — the honest client stays muted and receivers'
  `DefaultCallService` disables the incoming audio streams of accounts without `WRITE` in the room (routing's
  `CallMediaRouter` has no room or account concept). Typing indicators require `WRITE`,
  checked by receivers.
- **I16 — `SpaceId` value class** over the control room's `RoomId`.
- **I17 — GUI API:** a new `SpaceService` in `OrchestratorRuntime` (spaces, room tree,
  members, roles, offers, mutators); `RoomService.rooms` lists every room the local account sees, space rooms included
  (where the member is `ACTIVE` in them; never a control room or a room whose link is broken), each row with its
  `spaceId`, its effective `archived` and its display name from the right metadata scope; `SpaceService` keeps
  only space data (members, roles, room order and metadata, per-role access, offers), so the GUI reads one room
  list and groups it by `spaceId` (reverses the earlier "standalone rooms only" decision).
- **I18 — persisted eras and incremental judging:** *Superseded by the redesign (R1–R15).*
- **I19 — claim consistency, each `INVALID`:** *Superseded by the redesign (R1–R15).*
- **I20 — missing named tips:** *Superseded by the redesign (R1–R15).*
- **I21 — reactions and pins converge by group recompute:** the winner per (author, target,
  key) for reactions, and per target across every author for pins (so any admin can unpin any pin, a demoted
  admin's included; owner decision, Dec 11), is recomputed over the whole group — the maximal nodes by ancestry, node id
  breaking
  ties — on insert and whenever a group node's ancestry completes; the reprojector rebuilds
  every group. (A purely incremental compare at insert can misjudge an orphan as concurrent.)
  Pins share `message_reactions` with a `kind` column instead of a reserved key; the target and
  key are mirrored as projected `messages` columns (`mark_target`, `mark_key`, like `reply_to`)
  so the group is plain SQL.
- **I22 — render predicate:** `authorization` concerns `PIN` rows only (R12); `REACTION` and
  `PIN` rows never render as messages. Module B keeps today's membership predicate; C1
  replaces it in every room with the per-bit closure predicate (R4).
- **I23 — space-claim tips:** *Superseded by the redesign (R1–R15).*
- **I24 — space-room `rooms` rows:** *Superseded by the redesign (R1–R15).*
- **I25 — membership rows:** the room projector writes every room's `room_members`, the
  control room's included, with the new `access_bits` and `cause_node_id` columns, and the
  `room_access_boundaries` rows (R14).
- **I26 — one sync entry point for targeted rows:** `SyncCoordinator.requestFrontierSync`
  takes a candidate set; the joiner's gap rows (the offer's candidates) use it. The reconciler does not
  fetch a cited `cause` (§C.5).
- **I27 — space-parent orphans:** *Superseded by the redesign (R1–R15).*
- **I28 — role lifecycle kinds arrive in C2** (no wire stubs in C1); C1 derived the default
  role id (`uuidFromHash("YapYapDefaultRoleV1" || spaceId)`) and supported only it; C2 adds custom roles (kinds 17–21).
- **I29 — authorization changes reach open windows:** the room fold's commit publishes the
  room ids whose pin `authorization` values or access boundaries changed; open message windows
  re-read the affected items in `displayItems`.
- **I30 — one migration per module** (`2.sqm` A, `3.sqm` B, `4.sqm` C1, `5.sqm` C2 if C2 needs
  schema), each with the `CREATE TABLE` changes mirrored in the `.sq` files.
- **I31 — discovery by frontier probe, not catalog-minted sync rows:** *Superseded by the redesign (R1–R15).*

### Decisions (C1 as built)

Settled while building C1; each is a plain rule of the code.

- **Ban boundary.** Only banning an `ACTIVE` member makes the ban node its `READ` boundary. A `REMOVED` target keeps
  its old boundary; a never-member or `INVITED` target becomes `BANNED` with the boundary it has (none for a
  never-member). Unbanning a row without a boundary drops the row.
- **Per-bit concurrency for value sets.** Each bit of `SettingSet(defaultBits)`, `SetAccess` extra bits and
  `SpaceRoomAccessSet` is its own access key. A narrowed bit applies; a widened bit voided by a concurrent narrowing
  keeps its previous value.
- **Classification by diff.** A value-set event is classified per key as a diff against the author-seen value (the last
  write on that key in the event's ancestry). Membership events have an intrinsic direction (remove and ban narrow; add,
  invite, join and unban widen). An authorized narrowing-intent event is recorded even when it changes nothing.
- **The cause a reconciler cites** is the newest node of its local control-room frontier, not the node that last
  changed the key.
- **Stored extra bits and former owners.** `room_members.extra_bits` is stored (the reconciler compares it with the
  desired `extraBits`), and `space_former_owners` records the owners who handed the space over (the link rule's
  pending-handover case).
- **`AccessBit` is a public enum**; the GUI gets effective bits as `Set<AccessBit>` (`RoomDetails.accessBits`). The wire
  `AccessBits` stays core-internal.
- **Control-room genesis** seats only its author, who is the owner; a control room ignores `MemberAdd`. Joining a space
  is voluntary: an invite and a join, or an open policy.
- **A room of a space whose control room is not held is listed nowhere.** It is neither standalone nor linked until the
  control history folds; a room of a held control room that the catalog does not link stays standalone (the link
  rule).
- **Offers carry `joining`.** `SpaceOfferView.joining` is true once the local join is outstanding or done, so the GUI
  shows the offer as joining instead of offering Join again.
- **The speaker drop** for accounts without `WRITE` is done in `DefaultCallService` (it disables their incoming audio
  streams and mutes the local microphone when the local account lacks `WRITE`), not in routing's `CallMediaRouter`.

### Decisions (C2 as built)

- **Catalog tables.** `5.sqm` adds `space_roles(space_id, role_id)` (live custom roles only, read back in insertion
  order = creation order) and `role_assignments(space_id, role_id, account_id)`, both replaced per space with the rest
  of the catalog (`SpaceCatalog.roles` / `assignments`). Role metadata is stored under the new subject kind `ROLE`
  (subject id = the role uuid hex, scoped to the control room) and rewritten per control commit; a deleted role's
  metadata is replaced with nothing.
- **Desired state.** An `ACTIVE` non-admin member is `ACTIVE` in a room when the default role or any custom role it
  holds reads it; its `extraBits` are the union of its custom roles' bits on the room within `AccessBit.GRANTABLE`
  (`WRITE | REACT | PIN`). `AccessBits.of` writes a byte per eight bit indices; storage keeps `Int` masks, so storage
  indices stay below 31 and only known `AccessBit` values reach it (unknown wire bits are kept in the event, never
  stored).
  Admins keep empty extra bits; invitees follow the default role only.
- **Service.** `setRoomAccess` became `setRoleAccess(spaceId, roomId, roleId, bits)`. `createRole` mints a random
  `RoleId`; role writes that change no room (`createRole`, `setRoleMetadata`) run no reconcile pass. The default role
  is refused with `RoleNotFound` where a custom role is needed (assign, unassign, delete). `SpaceDetails.roles` lists
  the
  default role first, then custom roles in creation order (the GUI sorts by the `order` key); each lists its bits on
  every linked room.

---

## Build order & sequencing

0. **F** — forward compatibility (§C.10): the `UNSUPPORTED` verdict in the engine and the global
   fold, opaque content for every content type, unknown kinds and types decoding instead of
   failing, extension blocks on every event body, re-judging after an upgrade. First, because A
   adds a global kind and B adds node types (R21).
1. **A** — `UpdateAccountMetadata` codec (text entries + resource manifest) + fold rule + the
   receive-side projection policy + `metadata_entries` / `media_refs` commit + the
   latest-only transfer surface (push leg via `FileCarrier.pushFile` per GLOBAL member;
   fold-commit pull trigger with the consumer-side size/MIME check; the serve gate's
   owner-scoped leg; small-file-capped hot-key import) + AccountService write + `YYR2` export
   with `YYR1` kept decodable.
2. **B** — `REACTION` and `PIN` payloads + classification + `message_reactions` projection (group recompute, I21) +
   aggregation reads + the `messages.authorization` column with the
   room fold validating pins + the send debounce.
3. **C1** — the room-tier extensions (statuses, access bits and settings, the new kinds, the
   concurrency rule, the per-bit render predicate, room bans), proven by the extended room
   fuzzer; the control vocabulary and the catalog projection; space creation, room creation and
   linking; the space offer; the reconciler with its convergence test; `SpaceService` and the
   gating in the existing services. Default role only. GUI: space list, joinable rooms, calls
   on voice rooms only.
4. **C2** — custom-role events (§C.7) feeding the desired state's `extraBits` + the
   send/react/pin refusals on the role bits. GUI: role editor.
5. **C3** — remaining GUI (member management and bans, join policy, sending and accepting
   invites with the pending-invite list, room and space archive, the archived tab).

Guide.md updates that land with the same changes: §4 ownership rows (`room_members` gaining
`access_bits` / `cause_node_id`; `room_access_boundaries`; the new `rooms` columns;
`space_rooms` / `space_room_access`; `messages.authorization`; `message_reactions`;
`metadata_entries` / `media_refs` with the global fold and the room projector as writers;
`space_offers`), the file doc's serve-gate section (the owner-scoped media leg and the
control-room scope) and config note (the network-uniform metadata bound), §8 not-done list.
Schema changes ship with `.sqm` migrations (FKs off + `foreign_key_check`). room events.md gets
the room-tier extensions (§C.2) and the control vocabulary; the recovery-code doc and codec
comments get the `YYR2`/`YYR1` framing.
