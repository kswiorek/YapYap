# Friends, direct messages and room placement — design

Status: **implemented** (December 2026), phased in [`plan.md`](../../history/friends/plan.md); the self room (§10) is future work.
Landed behaviour moves into [`guide.md`](../../guide.md) and the layer docs per the same-change rule;
[`room events.md`](../room%20events.md) §2–§3 gain the `DIRECT` exceptions of §3 here in the same change.

Related: [`guide.md`](../../guide.md) (§4 data ownership, §7 the read-only node before confirmation, §8 not-done list),
[`room events.md`](../room%20events.md) (§2 the room model and self-certifying ids, §3 verdicts, §5 the serve gate, §6
the removal re-push, §12 statuses, access bits and the concurrency rule), [`spaces/spaces.md`](../spaces/spaces.md)
(the control room's precedent for room-type-specific vocabulary), [`gui-api.md`](../gui-api.md).

## 1. Goal and scope

YapYap's network is small and every device already knows every account, so friends are not a security boundary. They
are a filter on **what shows up by default**, modelled on Discord:

- search any account on the network, send a friend request, the other side accepts, declines or blocks;
- only friends are offered when creating a room;
- direct messages to anyone, friend or not, from their profile or a right-click on them;
- conversations nobody asked for go to a separate **Others** view (message requests) and move to the main list when
  you reply or become friends; blocked people's rooms go to a **Blocked** view.

Non-goals: any effect on space rooms (spaces have their own consent: invite and join); a per-room manual "move to
main" or "hide" (decided against: replying is how a conversation moves, as in Discord); account-private synced state
(planned separately, §10).

Requirements on the data:

- **F-R1** The relation of a pair is one state, folded from one DAG. It never diverges between the two accounts once
  both have synced their DM, and it is the same on every device of an account. The one exception is deliberate: a
  block is **silent** and known only to the blocker's account until it is lifted (§4.6).
- **F-R2** No friend or block data on GLOBAL. GLOBAL is read by the whole network; relations stay between the two
  accounts, end-to-end encrypted.
- **F-R3** Reuse the room machinery: rooms, the room fold, sync, the removal boundary. No new chain, no new transport
  traffic.
- **F-R4** A modified client that breaks the rules can at worst affect its own conversations, never other pairs'.
- **F-R5** No message is ever stranded: whatever either side writes to the other is in the one conversation both see,
  whichever devices were stale when it was written. (A blocker sees what was written during a block once it unblocks.)

A new device learns its relations by syncing its DMs, like everything else; nothing faster is needed.

## 2. Model in one paragraph

A **DM** is a new room type, `RoomType.DIRECT`, whose room id is **derived from the two accounts**, so a pair has
exactly one DM, known to every device of both without any exchange. Concurrent creations by different devices are
extra roots of that same DAG, merged by the next message. The DM's membership is fixed by its id: its fold ignores
every membership and admin event, and the engine rejects nodes by anyone outside the pair, judged from the node's
bytes and a lookup of pair ids. Both accounts write a new room event `RelationSet`; the fold reads all of them in
canonical order as one **pair state machine** (none, requested, friends), so both accounts hold the same
state. A **block** is silent: the blocker's fold makes the other account `REMOVED` in the DM, which stops every push
to it through the existing removal machinery, and the blocker's devices never serve or advertise the block. Where a
room is listed (Main, Others, Blocked, hidden) is a GUI decision over flags the core serves — its members, the
relation, and whether the local account wrote in it — never stored, never replicated.

## 3. DIRECT rooms

### 3.1 The pair-derived id

```
directRoomId(a, b) = uuidFromHash(SHA-256("YapYapDirectRoomV1" || lower(a, b) || higher(a, b)))
```

over the two distinct account ids, ordered by their bytes. The prefix differs from ordinary rooms' `"YapYapRoomIdV1"`,
so a DM id never collides with a genesis-derived one. It lives with the other id derivations in `RoomIds`.

Every device of both accounts computes the same id before either has synced anything, so **there is only ever one DM
per pair**. The races a per-creation id would allow (two first messages, two first friend requests, a stale device
starting a conversation that already exists) cannot split a conversation (F-R5).

### 3.2 The pair directory

`DirectRooms` (in `orchestrator/dag`) maps `directRoomId(a, b)` to the pair `{a, b}` for every pair of known accounts:
n (n−1)/2 hashes, about 800 for 40 accounts, rebuilt when the account set changes. It answers "is this room id a DM,
and whose" without any stored row, for the engine (§3.5), for messaging and for `RoomService` (§6.2). Removed accounts
stay in it (their DMs keep their history).

### 3.3 Genesis

- A `DIRECT` `RoomCreated` names exactly two distinct accounts, the author's among them, with no space id, no
  foreign owner, no bans and no settings, and its `roomId` must equal `directRoomId` of those two. The genesis name is
  ignored; the GUI shows the other account's display name.
- The engine's structural check (`DefaultDagEngine.structuralCheck`) derives per type: a `DIRECT` genesis checks the
  pair derivation and the shape above; any other type keeps the genesis-hash derivation, and a non-`DIRECT` genesis
  whose id matches neither is `REJECTED` as today. A `DIRECT` genesis of the wrong shape is `REJECTED` (malformed bytes
  of a kind this device knows). Only a member of the pair can sign a valid one, so the id stays self-certifying: an
  outsider cannot create a DM between two other accounts.
- **More than one genesis is normal.** A device mints a `DIRECT` genesis whenever it has no `VERIFIED` `DIRECT`
  genesis for the room stored (a provisional `UNKNOWN` row holding only orphans counts as none), then writes on top of
  it, and sends both. Every valid `DIRECT` genesis seats the same two accounts, so which one defines the room does not
  matter; the projector already takes the first in canonical order (`RoomEventProjector.resolveGenesis`). Two roots
  are two tips until the next node names both as parents. `createRoom`'s refusal of a second genesis stays for every
  other type; DMs are created only through their own path (§6.3).
- **Why several geneses are harmless.** A DM's genesis has no content beyond the pair and the type, both fixed by the
  id, so a later-arriving genesis that sorts first changes nothing the fold reads. Three places must not depend on
  *which* genesis defines the room:
    - the owner slot: the projection seats both accounts of a `DIRECT` room as `MEMBER`, never `OWNER`, so a different
      defining genesis cannot flip a visible role (the slot grants nothing in a DM anyway, §3.4);
    - the GUI shows no "created the room" line for a DM;
    - the outsider rule and the freeze key on the room's id and type, which every valid genesis states identically.
  Sync, frontiers, ancestry and the render predicate already handle a DAG with several roots: each is a node without
  parents, and a later node names both tips.
- Anyone may write a first message to anyone, exactly as anyone may create a standalone room today. Consent is handled
  by placement (§5), not by membership.

### 3.4 A DM is frozen

The fold of a `DIRECT` room applies **only** its genesis, `RelationSet` and pins. Every other room event —
`MemberAdd`, `MemberRemove` (including self-leave and the owner handover), `MemberInvite`, `MemberJoin`, `MemberBan`,
`MemberUnban`, `AddAdmin`, `RemoveAdmin`, `SetAccess`, `SettingSet`, and the control vocabulary — is stored and
ignored, as the control vocabulary is in ordinary rooms today.

- Both accounts are `ACTIVE` and hold `READ | WRITE | REACT | PIN`, with one exception: an account blocked by the other
  is `REMOVED`, its removal node the block (§4.6). The owner slot exists in the fold's shadow state but grants nothing:
  neither side can ban, narrow, archive or lock the other out by any event but its own block.
- **A DM cannot be left.** There is no leave action for a DM; an unwanted conversation is blocked (§4) or left
  unanswered in Others. A "close DM" waits for account-private synced state (§10).
- No access events means no access boundaries besides a block's: render and serve read the two member rows only.

### 3.5 Outsiders are rejected

Because the id is computable from two account ids, anyone can address a DM. Unguessable ids would not stop writes
anyway (in an ordinary room anyone who ever learned the id, a former member included, can write nodes that are stored
and hidden), and an unguessable DM id would need a secret shared by every device of both accounts: none exists (an
account's signing key is on its first device only; device-key agreement differs per device pair), and establishing
one is a handshake that brings the race back. A DM instead enforces its fixed membership directly:

- **A node whose room id is a DM in the pair directory (§3.2) and whose author account is not one of that pair is
  `REJECTED`** — genesis or not, before or after any genesis is stored. The verdict depends on the node's bytes and the
  directory lookup alone, like authorship depends on the bytes and the author's key, so the authenticity-only doctrine
  of `room events.md` §3 holds and nothing is ever re-judged.
- A node in a DM whose pair includes an account this device does not know yet misses the lookup and is judged as an
  ordinary node. That cannot matter: an outsider never learns the ids of real DM nodes (they are served only to the
  pair) and cannot produce a valid root, so its node stays an orphan or ancestry-incomplete forever — never folded,
  chained or rendered.
- `REJECTED` nodes are stored (store-don't-drop) and never rendered, served, synced or advertised.
- A modified client adding a third account produces an event every honest device ignores, and the third account's
  nodes are rejected (F-R4).

What an outsider who computes a DM's id can still do: make the pair's devices store a few rejected nodes — as any
network member already can for any room id it knows; rate limiting is the existing open item (the provenance bit,
`room events.md` §7). It cannot read a DM, nor learn by asking whether one exists: the serve gate gives a non-member
nothing. A DM's existence shows only in traffic between the two accounts' devices, which relays see anyway.

### 3.6 Existing rooms

`DIRECT` is a new wire value of the room type (3, free since `UNKNOWN` moved to −1; room types are stored by name), so
existing two-person rooms stay what their genesis says they are: ordinary two-person group rooms (`TEXT_CHANNEL`).
Nothing is rewritten — genesis bytes are fixed by their author and the room id is their hash. Existing messages were
test data; testers start new DMs. The GUI stops guessing DMs from the member count (`RoomDetails.isGroup`): an unnamed
group room is titled by its members' names after the people icon (§7.3). No store needs clearing; the schema change
is the new `room_relations` table (§6.4) and its migration.

Devices on an older version see a DM as `UNSUPPORTED` ("update to open") and store `RelationSet` as `UNSUPPORTED`;
every tester updates, so this is accepted.

### 3.7 Prerequisite: no writes before the local device is confirmed (landed)

A device added to an existing account runs on a key-less stand-in account until the global fold confirms it under
its real account. On the stand-in, `directRoomId(standIn, X)` names a room that is not the pair's DM, so a DM write or
a relation action from it would land in the wrong room. This is closed by the general rule of
[`guide.md`](../../guide.md) §7, already built: the DAG engine refuses every room append while the local device is
provisional (`DagException.LocalDeviceUnconfirmed`), and the GUI is read-only meanwhile. `FriendService` and the DM
mint write through the engine, so they inherit it.

## 4. Relations

### 4.1 The event

`RelationSet` (room event kind **22**) carries a value byte — `0` none, `1` `FRIEND`, `2` `DECLINED`, `3` `BLOCKED` —
and the optional `WireExtensions` block. Its subject is the author's account; it has no target (the target is the
DM's other account). A value this version does not know decodes as the local-only `UNSUPPORTED`, and the engine
judges the node `UNSUPPORTED` (stored, never folded, judged again after an upgrade), like an unknown event kind. It
takes effect only in a `DIRECT` room; anywhere else (group
rooms, space rooms) it is stored and ignored. Its authors are the pair by §3.5.

The value is what its author wants; what it *does* depends on the pair state at its position (§4.2).

### 4.2 The pair state

The fold reads every `RelationSet` of both accounts in canonical order against one **base state** of the pair, plus a
**block** per account on top of it (§4.6). X is the event's author, Y the other account:

| Base state        | X writes   | New base state                            |
|-------------------|------------|-------------------------------------------|
| none              | `FRIEND`   | X requested                               |
| X requested       | none       | none (withdrawn)                          |
| Y requested       | `FRIEND`   | friends                                   |
| Y requested       | `DECLINED` | none (declined)                           |
| friends           | none       | none (removed)                            |
| friends           | `DECLINED` | none (removed)                            |
| any               | `BLOCKED`  | none, and X's block is on (§4.6)          |
| any, X's block on | none       | unchanged, and X's block is off (unblock) |

Every other combination is a no-op (a second request, a decline of nothing, any relation event by an account while the
other's block is on). The fold keeps nothing of a decline: its time is read from the `DECLINED` node itself (§4.4).

**Concurrency** uses the existing rule of [`room events.md`](../room%20events.md) §12, "Concurrent narrowing beats
widening", with two keys:

- the pair's relation key: `FRIEND` is the only **widening**; none, `DECLINED` and `BLOCKED` are **narrowings**, also
  where they change nothing at their position;
- each account's block key: `BLOCKED` **narrows** (a repeated block too), an unblock **widens** (none written while
  its author's block is on, as the node's own ancestry shows it, is an unblock and acts on this key only, so two
  devices unblocking at once both unblock).

A widening concurrent with an applied narrowing on the same key is void; everything else applies in canonical order.
So a withdraw racing an accept ends with no friendship, a phone accepting while the desktop blocks ends blocked, an
unblock racing a re-block stays blocked, and two first requests sent at once end as friends (the second `FRIEND` meets
"the other requested"), whichever order they sort in.

### 4.3 What each side sees

| Base state                  | Me (X)                                      | Them (Y)                                     |
|-----------------------------|---------------------------------------------|----------------------------------------------|
| none                        | strangers                                   | strangers                                    |
| X requested                 | my outgoing request (Withdraw)              | an incoming request (Accept, Decline, Block) |
| friends                     | friends                                     | friends                                      |
| none, after Y declined mine | "declined your request" until I dismiss it  | strangers                                    |
| my block on                 | blocked (Unblock)                           | whatever the base state was before my block  |

No DM, or no relation events in it: strangers.

### 4.4 Actions

| Action              | Writes     |
|---------------------|------------|
| Add friend / accept | `FRIEND`   |
| Withdraw request    | none       |
| Remove friend       | none       |
| Decline             | `DECLINED` |
| Block               | `BLOCKED`  |
| Unblock             | none       |

- Sending a request to someone whose request to me is pending is an accept.
- **Decline times are read, not folded.** `FriendService` reads the DM's `VERIFIED` `RelationSet` nodes (a DM holds
  only a handful) and serves two times per account: when I last declined theirs, and when they last declined mine.
  The second shows as "declined your request" while it is newer than anything I wrote in the DM since; a new request
  or a dismissal ends it. The comparison uses the nodes' signed times; a race between a decline and my withdraw may
  show the notice wrongly, which only affects display.
- **The cooldown is the GUI's.** A request from an account I declined less than 30 days ago is held back: it appears
  in no Pending list, badge or notification until the 30 days have passed, then shows like any request. Menus offer
  Add friend for it, which accepts it. The requester is not restricted. Every device of the account reads the same
  nodes, so they hold back alike; nothing of it enters the fold or the wire.
- The declining account adding the other later is a fresh request from it (the declined request does not stand).
- Every action writes into the pair's DM, minting a genesis first when this device has none (§3.3). A request alone
  carries no message, so on the other side the DM stays hidden and the request shows only in the Pending view (§5.3).
- Dismissing "declined your request" writes none (Withdraw), so it reaches every device of the account. A none at none
  changes nothing in the fold, but is a narrowing: a request from the other account concurrent with the dismissal is
  void.

### 4.5 What is visible

Relation states live inside the DM: end-to-end encrypted to its two accounts, invisible to everyone else (F-R2).
Requests, declines and removals are seen by both accounts; a decline is shown to the requester as "declined your
request", a removal only as the friendship being gone. A block is not seen by the blocked account (§4.6).

### 4.6 Silent blocks

A block ends the friendship (the base state becomes none) and, on the blocker's devices, makes the other account
`REMOVED` in the DM with the block node as its removal node; an unblock restores it to `ACTIVE`, admitted by the
unblock node. The fold does this like any removal (`put`, `restoreFormer`), so the rest follows from existing
machinery:

- **No pushes.** Every fan-out (messages, room events, calls, typing) reads `ACTIVE` members, so nothing is pushed to
  the blocked account any more, the block event included; the blocker's own other devices get it as usual.
- **Nothing rendered** from the blocked account after the block (the render predicate's removal boundary). After an
  unblock the row is `ACTIVE` again and the boundary is gone, so what they wrote during the block appears.
- **History on unblock.** The unblock is an admission, so the blocker's devices push the history the blocked account
  missed (`DefaultRoomHistoryPush`).

Three places treat a removal in a DM differently, so the block itself never leaves the blocker's account:

- **Serve** (`RoomVisibility`): a `REMOVED` account in a DM sees everything **except the block node and its
  descendants** (a new `VisibilityScope`), not "the removal node and its ancestors". What they wrote after the block
  stays servable: they hold it anyway. The file serve gate shares the rule.
- **Frontiers** (`DefaultFrontierSnapshotProvider`): the blocked account is pinged with the frontier of that same
  visible set, where a removed member of a group room gets no frontier for the room at all.
- **No removal re-push** (`DefaultSyncCoordinator.rePushRemoval`) in a DM.

The blocker's GUI replaces the DM's composer with "Unblock to message". The blocked account keeps writing; its
messages are acknowledged by push as before and stay hidden on the blocker's side.

Accepted leaks: a message the blocked account sends through a relay while the blocker is offline never gets the
frontier-based "delivered" (it looks like a slow peer); after an unblock the blocked account syncs the block and unblock
events, so a modified client can see that a block happened (the standard GUI shows no relation history).

If both accounts' blocks end up active on one device (only a modified client sends its own block), both rows are
`REMOVED`; the Blocked tab still lists the block, so it can be lifted.

## 5. Placement

Placement is a **GUI decision**. The core serves flags that would otherwise need a scan of every message; the GUI
combines them with the relations and decides which list a room goes to, what notifies and what rings. Every input is
a fact about the DAGs, so every device of an account places a room the same way.

### 5.1 Flags the core serves

On the room details, per room:

- the room's type, its `ACTIVE` members, and for a DM the other account;
- **own content**: a rendered `Text` or `Call` node by my account exists in the room (reactions, pins and room events
  do not count, so reacting to a request does not move it);
- **others' content**: a rendered `Text` or `Call` node by another account exists;
- **own start** (group rooms only): my account authored the room's genesis or joined it by `MemberJoin`. A DM's
  genesis is minted by whichever write comes first, a bare friend request included, so it says nothing about intent
  and has no such flag.

Friendship and blocks come from `FriendService` (§6.1).

### 5.2 Rules (first match wins)

**Space rooms and control rooms**: unchanged (control rooms stay unlisted). Friends and blocks do not affect them in v1.

**Rooms I am not `ACTIVE` in**: unlisted, as today.

**DM** with account X:

1. I blocked X → **Blocked**
2. X is a friend, or own content → **Main**
3. others' content → **Others**
4. otherwise → hidden (a bare friend request, or nothing at all)

**Group room** (any other standalone room):

1. any other `ACTIVE` member is someone I blocked → **Blocked** (always, even with my own messages in it: blocking is
   a conscious choice, and the block confirmation says so)
2. any other `ACTIVE` member is a friend, or own content, or own start → **Main**
3. otherwise → **Others** (listed even without content)

So writing to someone who is not a friend — a DM, or a group room you created — puts the room on your Main list; a
reply moves a room from Others to Main; a new friendship moves every room with that friend to Main. Removing a friend
leaves rooms with your own content on Main and drops the rest back to Others; unblocking returns rooms to wherever the
other rules put them.

**Removed accounts** do not change placement: a conversation with an account removed from the network keeps its
history and stays where its own content puts it, showing the account as removed. Relations with a removed account are
ignored, and the friends list, Pending and the pickers show `ACTIVE` accounts only.

### 5.3 What follows placement

- **Pending view.** Friend requests are read from relations, never from placement: an incoming request whose DM has no
  content still appears in Friends → Pending (with a badge and a notification, seen-state kept locally like read
  state). Requests within the cooldown after my decline (§4.4) and requests while I block do not.
- **Declines.** "Declined your request" shows in Pending until dismissed.
- **Notifications**: Main as today; Others no toast or sound, only the count on its entry; Blocked and hidden rooms
  nothing (the notifier and the taskbar badge both).
- **Calls** ring only in Main rooms. Call presence in other rooms is still shown inside the room.
- **Typing indicators** are sent and shown only in Main rooms: reading a message request does not reveal itself.
- **Media from strangers**: in Others and Blocked rooms, attachments and link embeds load only on click. Once a room
  is on Main they behave as today.
- **Space offers** from an inviter I blocked are hidden from the offer inbox's GUI list.

## 6. Core

### 6.1 `FriendService` (`runtime.friends`)

A new runtime service, one concern like `SpaceService`:

- a hot `StateFlow` of relations: friends, incoming requests, outgoing requests, my declined requests (with when),
  when I last declined each account (for the GUI's cooldown), blocked accounts;
- suspend actions `request`, `withdraw`, `decline`, `removeFriend`, `block`, `unblock`, each answering with a sealed
  result (refusals such as an unknown or removed account, the local account, not ready).

### 6.2 `RoomService` additions

- `directRoom(account)`: the pair's room id (`directRoomId`), whether or not anything exists yet.
- `room(roomId)` answers for a DM with no stored row from the pair directory: the pair as `ACTIVE` members, full bits,
  empty history, so the GUI can open it. The first write through `MessagingService`, `CallService` or `FriendService`
  mints the genesis if this device has none (§3.3).
- The placement flags of §5.1 on the room details. The lookup of existing group rooms with an exact `ACTIVE` member
  set (for the duplicate prompt, §7.5) is the GUI's: it already holds every room's members and latest activity.
- Membership actions on a DM (add, remove, leave, admin, invite, ban) are refused with a `DirectRoom` refusal.
- Room creation keeps creating group rooms; `DIRECT` rooms come into being only through the first write to a pair.

### 6.3 Engine

- Per-type genesis derivation and the `DIRECT` shape (§3.3); the outsider rule from the pair directory (§3.5).
- A `DIRECT` genesis path beside `createRoom` that mints a genesis, under the engine's lock, only when no `VERIFIED`
  `DIRECT` genesis is stored.

### 6.4 Fold, projection, sync and data

- The room fold: the freeze (§3.4), the pair state machine with its two keys (§4.2), the block as a removal and the
  unblock as a restore (§4.6), each narrowing recorded through the existing fixpoint like every access key.
- The projection seats both accounts of a `DIRECT` room as `MEMBER` (§3.3).
- `room_relations`, one row per DM: room id, base state, the requester and the request's time (while requested) and
  the cause node. A block has no column: it is the other account's `REMOVED` row with the block as its removal node.
  Written by the room projector's commit inside the same `RoomFoldStore` transaction. Owner: orchestrator; writer: the
  room fold through the room projector. Guide §4 gains
  the row in the same change.
- Sync: the DM serve scope, the frontier of the visible set and no removal re-push in a DM (§4.6).
- Friendship and the placement flags are queries over `rooms`, `room_members`, `room_relations` and `messages`, one
  statement per read (no query per room).
- `RoomStateChange` reports relation changes so the service flows and the room list refresh.

### 6.5 Wire, config and API

- `RoomType.DIRECT` and `RelationSet` (kind 22) are new protocol values with codecs and round-trip tests. They live in
  DAG content and add no routing metadata, so no observability profile changes.
- `FriendService`, the placement flags and the new `RoomService` members join the GUI API (`PublicApiSurfaceTest`,
  [`gui-api.md`](../gui-api.md)).

## 7. GUI

### 7.1 Entry points

- **Right-click** (and the profile card) on any account — space member list, message author, search result: Profile,
  Message, Add friend / Withdraw request / Accept / Remove friend, Block / Unblock.
- **Message** opens the pair's DM (§6.2).

### 7.2 Friends home

A home screen in the Discord shape, opened where the chat goes beside the room list on wide windows, tabs **Online / All / Pending / Blocked**, and **Add friend**: a search over every
`ACTIVE` account on the network, each result offering Message and Add friend. Pending lists incoming requests (Accept,
Decline, Block), outgoing ones (Withdraw) and declined ones (Dismiss).

### 7.3 Room list

Main lists the rooms §5.2 places there. **Message requests** (Others) and **Blocked** are separate views, each reached
from one entry with a count. A DM shows the other account's name and avatar and has no add-member action; its
place says to create a group room instead. A group room without a name is titled by its other members' names, shown
after the people icon in the room list, the chat header and the switcher, so it is never mistaken for a DM. A group room's avatar is built from its other
`ACTIVE` members: one member's picture, two members' pictures overlapping, the people icon for three or more; a DM's is
the other account's picture.

### 7.4 Account pickers

Every account picker (create room, add members to a group room, invite to a space) behaves the same:

- by default it lists **friends**, plus the other members of rooms on my Main list (the GUI already holds both);
- typing narrows that list;
- an account outside it appears only when the typed text matches its display name **exactly** (every match, since
  names are not unique);
- only `ACTIVE` accounts, never the local one.

If adding Main-list members turns out to tangle the picker code, friends alone are enough; the exact-name escape
hatch keeps everyone reachable.

### 7.5 Creating rooms

- The create-room dialog always creates a group room; DMs come from Message.
- When the chosen members already have a conversation — the DM, for a single account with content in it, or a group
  room with exactly that `ACTIVE` member set — the dialog asks: "A conversation with this account already exists, are
  you sure?" **Show** opens it (the DM, or the most recently active matching group room), **Cancel** closes the
  prompt, **Yes** creates the group room anyway (a two-person group room can grow later; a DM cannot).

### 7.6 Blocking

The block prompt states the consequences: the friendship ends, their DM and every group room they are in move to
Blocked, they stop showing in requests, nothing more of yours reaches them in the DM and nothing of theirs shows
until you unblock, and they are not told. A blocked DM's composer is replaced by "Unblock to message".

## 8. Tests

- Codec round trips for `RoomType.DIRECT` and `RelationSet`, including extensions; an unknown value decodes as
  `UNSUPPORTED` and its node is judged `UNSUPPORTED`.
- `directRoomId`: symmetric in its arguments, distinct from genesis-derived ids, refuses a pair of one account. The
  pair directory: rebuilt on account changes, removed accounts kept.
- Engine: every malformed `DIRECT` genesis (three accounts, author outside the pair, wrong id, space id, owner,
  settings, bans) `REJECTED`; a valid genesis by either side `VERIFIED`; two geneses in one room, and nodes on both
  roots merged by a later node; outsider nodes `REJECTED` before and after a genesis is stored; no genesis minted when
  one is stored.
- Fold: the freeze (every ignored event kind, a hacked `MemberAdd` included), `RelationSet` ignored outside `DIRECT`,
  the state-machine table row by row, the concurrency cases of §4.2 in both canonical orders, a block as a removal
  and an unblock as a restore, relation events of a blocked account ignored. A fuzzer for the DM fold, paired with the
  existing fold fuzzers.
- The races of F-R5: two first messages from both sides, a stale device writing into a DM it has not synced — one
  conversation, every message rendered, on both sides.
- Two geneses in either canonical order: the same members, both `MEMBER`, the same relation.
- Silent block: no push to the blocked account, the block node and its descendants never served, the frontier of the
  visible set advertised, no removal re-push; on unblock the history push runs and the messages written during the
  block render.
- Placement flags (core): own content, others' content and own start, each from rendered `Text` and `Call` only, one
  query for the whole room list.
- Placement (GUI): a decision table over every rule in §5.2, plus the transitions (reply, befriend, unfriend, friend
  joins a group, block, unblock, account removed); notifier, ringing, typing and media-on-click filters; the pickers'
  default list and exact-name match.
- Services: action results and refusals, Pending from a content-less DM, the decline times and dismissal; the GUI's
  cooldown.

## 9. Alternatives considered

- **Relation edges on GLOBAL** (a self-subject event like `UpdateAccountMetadata`). Simplest to order, but publishes
  every friendship, decline and block to the whole network and adds traffic to GLOBAL (F-R2). Rejected.
- **Friend markers in any shared room** (an invite and an accept anywhere the two meet). Friendship would depend on
  several DAGs with no shared order, so an accept in one room and an unfriend in another have no defined winner, and a
  device that synced only one of them disagrees (F-R1). Rejected.
- **A canonical DM among several** (genesis-derived DM ids; the lowest id holding relation events counts, relation
  states carried over to it, the others read-only). Converges, but strands messages written into a losing DM during a
  race, and a single stale device creating a DM that sorts first would hide a whole established conversation (F-R5).
  Copying messages over cannot fix it: a device can re-sign only its own account's messages, and replies and
  reactions would still point at the originals. Replaced by the pair-derived id.
- **An unguessable DM id** (a secret shared by the pair in the hash). Needs a secret on every device of both accounts,
  which only a handshake creates, and the handshake reopens the race. Replaced by rejecting outsiders (§3.5), which
  protects a DM better than an unguessable id protects an ordinary room.
- **Judging outsiders once a genesis lands** (re-verifying the room's earlier nodes). Their nodes are `VERIFIED`, and
  the engine has no `VERIFIED → REJECTED` transition; it was never needed, since such nodes cannot complete their
  ancestry. Replaced by the pair directory, which judges from the bytes alone.
- **A DM as a standalone room whose current members are exactly the pair.** A third account added by a modified client
  would change what the room is for both accounts. Replaced by the frozen `DIRECT` type (§3.4).
- **DIRECT derived from the genesis shape** (any standalone room created with two accounts). Needs no new wire value,
  but forbids two-person group rooms and re-folds existing rooms' member adds. Rejected; old rooms were test data.
- **One relation state per account** (each account's own `FRIEND` / `DECLINED` / `BLOCKED`, friends when both say
  `FRIEND`). After a friend is removed, the remover's side sees the other's old `FRIEND` as a new incoming request, and
  an unblock resurfaces old requests. Replaced by the pair state machine (§4.2).
- **A sticky decline** (a declined account's requests hidden for good). Replaced by the cooldown (§4.4).
- **A rejected state in the fold** (the decline kept in `room_relations`, carried through the requester's next request,
  the cooldown and its refusal in the core, the dismissal in the GUI's preferences). Replaced by reading the decline
  nodes and a GUI cooldown (§4.4), after the pragmatic review.
- **An `UNBLOCK` value.** None already means only unblock while its author's block is on, since a block ends every
  request and friendship. The real gap was an unknown value reading as none, closed by `UNSUPPORTED` (§4.1).
- **Visible blocks** (the block event reaches the blocked account). Replaced by silent blocks on the removal
  machinery (§4.6).
- **A manual per-room "move to Main" / "hide".** Needs account-private synced state, and replying already moves a
  conversation. Rejected.

## 10. Future work

- **Account-private synced state: the self room.** A DM of an account with itself (`directRoomId(a, a)`, today
  refused), synced by every device of the account like any room. It carries notes to self (`Text`) and private
  settings: a new room event setting a key to a value, folded last-writer-wins into one projected table, behind a small
  service. Planned uses: a "close DM" that hides a DM from Main
  without blocking, mutes. Not for high-rate state such as per-message read markers: every change is a DAG node kept
  forever. Its own short design comes after friends.
- Collapsing a blocked account's messages inside space rooms.
- Rate limiting rejected writes (the provenance bit, `room events.md` §7).
