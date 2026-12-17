# Friends, direct messages and room placement — design

Status: **design converged** (December 2026), not implemented. Landed behaviour moves into [`guide.md`](guide.md) and
the layer docs per the same-change rule; [`room events.md`](room%20events.md) §2–§3 gain the `DIRECT` exceptions of
§3 here in the same change.

Related: [`guide.md`](guide.md) (§4 data ownership, §8 not-done list), [`room events.md`](room%20events.md) (§2 the
room model and self-certifying ids, §3 verdicts, §12 statuses, access bits and the concurrency rule),
[`spaces/spaces.md`](spaces/spaces.md) (the control room's precedent for room-type-specific vocabulary),
[`gui-api.md`](gui-api.md).

## 1. Goal and scope

YapYap's network is small and every device already knows every account, so friends are not a security boundary. They
are a filter on **what shows up by default**, modelled on Discord:

- search any account on the network, send a friend request, the other side accepts, declines or blocks;
- only friends are offered when creating a room;
- direct messages to anyone, friend or not, from their profile or a right-click on them;
- conversations nobody asked for go to a separate **Others** view (message requests) and move to the main list when
  you reply or become friends; blocked people's rooms go to a **Blocked** view.

Non-goals: hiding a relation from the two accounts involved (a block is visible to the blocked account, §4.5); any
effect on space rooms (spaces have their own consent: invite and join); a per-room manual "move to main" or "hide"
(decided against: replying is how a conversation moves, as in Discord).

Requirements on the data:

- **F-R1** Friendship is one fact per pair of accounts. It never diverges between the two accounts once both have
  synced their DM, and it is the same on every device of an account.
- **F-R2** No friend or block data on GLOBAL. GLOBAL is read by the whole network; relations stay between the two
  accounts, end-to-end encrypted.
- **F-R3** Reuse the room machinery: rooms, the room fold, sync. No new chain, no new transport traffic.
- **F-R4** A modified client that breaks the rules can at worst affect its own conversations, never other pairs'.
- **F-R5** No message is ever stranded: whatever either side writes to the other is in the one conversation both see,
  whichever devices were stale when it was written.

A new device learns its relations by syncing its DMs, like everything else; nothing faster is needed.

## 2. Model in one paragraph

A **DM** is a new room type, `RoomType.DIRECT`, whose room id is **derived from the two accounts**, so a pair has
exactly one DM, known to every device of both without any exchange. Concurrent creations by different devices are
extra roots of that same DAG, merged by the next message. The DM's membership is fixed by its id: its fold ignores
every membership and admin event, and the engine rejects nodes by anyone outside the pair. Inside the DM each account
holds one **relation state** towards the other (`FRIEND`, `DECLINED`, `BLOCKED` or none), set by a new room event
`RelationSet` that only changes its author's own state. Two accounts are **friends** when both states are `FRIEND`.
Where a room is listed (Main, Others, Blocked, hidden) is a GUI decision over flags the core serves — its members,
the relations, and whether the local account wrote in it — never stored, never replicated.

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

### 3.2 Genesis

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
  it. Every valid `DIRECT` genesis seats the same two accounts, so which one defines the room does not matter; the
  projector already takes the first in canonical order (`RoomEventProjector.resolveGenesis`). Two roots are two tips
  until the next node names both as parents. `createRoom`'s refusal of a second genesis stays for every other type;
  DMs are created only through their own path (§6.2).
- **Why several geneses are harmless.** A DM's genesis has no content beyond the pair and the type, both fixed by the
  id, so a later-arriving genesis that sorts first changes nothing the fold reads. Three places must not depend on
  *which* genesis defines the room:
    - the owner slot: the projection seats both accounts of a `DIRECT` room as `MEMBER`, never `OWNER`, so a different
      defining genesis cannot flip a visible role (the slot grants nothing in a DM anyway, §3.3);
    - the GUI shows no "created the room" line for a DM;
    - the outsider rule and the freeze key on the room's type and pair, which every valid genesis states identically.
  Sync, frontiers, ancestry and the render predicate already handle a DAG with several roots: each is a node without
  parents, and a later node names both tips.
- Anyone may write a first message to anyone, exactly as anyone may create a standalone room today. Consent is handled
  by placement (§5), not by membership.

### 3.3 A DM is frozen

The fold of a `DIRECT` room applies **only** its genesis and `RelationSet`. Every other room event — `MemberAdd`,
`MemberRemove` (including self-leave and the owner handover), `MemberInvite`, `MemberJoin`, `MemberBan`,
`MemberUnban`, `AddAdmin`, `RemoveAdmin`, `SetAccess`, `SettingSet`, and the control vocabulary — is stored and
ignored, as the control vocabulary is in ordinary rooms today.

- Both accounts are `ACTIVE` for the room's whole life and hold `READ | WRITE | REACT | PIN`. The owner slot exists in
  the fold's shadow state but grants nothing: neither side can ban, narrow, archive or lock the other out.
- **A DM cannot be left.** There is no leave action for a DM; an unwanted conversation is blocked (§4) or left
  unanswered in Others. A local "close DM" is an open item (§10).
- No room events means no access boundaries: render and serve read the two `ACTIVE` rows only.

### 3.4 Outsiders are rejected

Because the id is computable from two account ids, anyone can address a DM. Unguessable ids would not stop writes
anyway (in an ordinary room anyone who ever learned the id, a former member included, can write nodes that are stored
and hidden), and an unguessable DM id would need a secret shared by every device of both accounts: none exists (an
account's signing key is on its first device only; device-key agreement differs per device pair), and establishing
one is a handshake that brings the race back. A DM instead enforces its fixed membership directly:

- **A node in a `DIRECT` room whose author account is not one of the pair is `REJECTED`.** The pair follows from the
  id and never changes, so this is a structural fact about the room, like the id derivation — not authorization at a
  position — and the authenticity-only doctrine of `room events.md` §3 holds.
- Nodes stored before any `DIRECT` genesis (orphans of a room whose type is still `UNKNOWN`) are judged when the first
  one lands, through the same re-verification pass that settles `PENDING` nodes. A room id alone does not say whether
  a room is a DM, so they cannot be judged earlier.
- `REJECTED` nodes are stored (store-don't-drop) and never rendered, served, synced or advertised.
- A modified client adding a third account produces an event every honest device ignores, and the third account's
  nodes are rejected (F-R4).

What an outsider who computes a DM's id can still do: make the pair's devices store a few rejected nodes — as any
network member already can for any room id it knows; rate limiting is the existing open item (the provenance bit,
`room events.md` §7). It cannot read a DM, nor learn by asking whether one exists: the serve gate gives a non-member
nothing. A DM's existence shows only in traffic between the two accounts' devices, which relays see anyway.

### 3.5 Existing rooms

`DIRECT` is a new wire value of the room type, so existing two-person rooms stay what their genesis says they are:
ordinary two-person group rooms (`TEXT_CHANNEL`). Nothing is rewritten — genesis bytes are fixed by their author and
the room id is their hash. Existing messages were test data; testers start new DMs. No store needs clearing; the
schema change is the new `room_relations` table (§6.3) and its migration.

### 3.6 Prerequisite: no writes before the local device is confirmed

A device added to an existing account runs on a key-less stand-in account until the global fold confirms it under
its real account (guide §7). On the stand-in, `directRoomId(standIn, X)` names a room that is not the pair's DM, so a
DM write or a relation action from it would land in the wrong room. Today only some writes wait for confirmation
(the account and admin services and prekey publishing check `isDeviceProvisional`); messaging, rooms and spaces do
not.

Friends depends on a general mechanism, built separately and before it: **the whole node is read-only until the local
device is confirmed.** One readiness state the services share; every write path (messages, reactions, pins, room and
space actions, file sends, relation actions) refuses with one typed refusal while it holds; the GUI shows the node as
read-only with the existing newcomer banner. This closes the stand-in hole for every feature, not only DMs.

## 4. Relations

### 4.1 The event

`RelationSet` (room event kind **22**) carries a state byte — `0` none, `1` `FRIEND`, `2` `DECLINED`, `3` `BLOCKED` —
and the optional `WireExtensions` block. Its subject is the author's account; it has no target (the target is the
DM's other account). An unknown state value reads as none, the narrowest meaning (no friendship, no block). It takes
effect only in a `DIRECT` room; anywhere else (group rooms, space rooms) it is stored and ignored. Its authors are
the pair by §3.4.

### 4.2 Per-author state and concurrency

Each account's state is its own access key, `(author, RELATION)`, judged with the existing rule of
[`room events.md`](room%20events.md) §12, "Concurrent narrowing beats widening":

- writing `FRIEND` is the only **widening**; every other write (`DECLINED`, `BLOCKED`, none) is a **narrowing**;
- a `FRIEND` write concurrent with an applied narrowing by the same account is void;
- sequential writes, and concurrent narrowings, apply last-writer-wins in canonical order.

Only devices of the same account can race on a key — the two accounts never write each other's state. A phone
accepting while the desktop blocks ends blocked, on every device. Two first requests sent at once both land in the
one DM, so the two accounts are simply friends.

### 4.3 Friendship

| My state → them | Their state → me | Meaning                                                           |
|-----------------|------------------|-------------------------------------------------------------------|
| `FRIEND`        | `FRIEND`         | **friends**                                                       |
| `FRIEND`        | none             | my outgoing request                                               |
| none            | `FRIEND`         | their incoming request                                            |
| `FRIEND`        | `DECLINED`       | they declined; I keep seeing my request as pending                |
| `DECLINED`      | `FRIEND`         | I declined them; their requests stay hidden from my incoming list |
| `BLOCKED`       | any              | I blocked them                                                    |
| any             | `BLOCKED`        | they blocked me; my GUI shows it (§4.5)                           |

No DM, or no states in it: strangers.

### 4.4 Actions

| Action                | Writes (my state) |
|-----------------------|-------------------|
| Add friend / accept   | `FRIEND`          |
| Withdraw request      | none              |
| Remove friend         | none              |
| Decline               | `DECLINED`        |
| Block                 | `BLOCKED`         |
| Unblock               | none              |

- Sending a request to someone whose request to me is pending is an accept: both states become `FRIEND`.
- A decline is sticky on my side: if they withdraw and request again, my `DECLINED` still hides it. Only I change it,
  by adding them myself (friends at once if their request stands) or by blocking.
- Every action writes into the pair's DM, minting a genesis first when this device has none (§3.2). A request alone
  carries no message, so on the other side the DM stays hidden and the request shows only in the Pending view (§5.3).

### 4.5 What is visible

Relation states live inside the DM: end-to-end encrypted to its two accounts, invisible to everyone else (F-R2). The
other account necessarily holds my state, including a block or a decline, and the GUI shows it as it is ("blocked",
"declined") — the information is already on their device.

## 5. Placement

Placement is a **GUI decision**. The core serves flags that would otherwise need a scan of every message; the GUI
combines them with the relations and decides which list a room goes to, what notifies and what rings. Every input is
a fact about the DAGs, so every device of an account places a room the same way.

### 5.1 Flags the core serves

On the room details, per room:

- the room's type, its `ACTIVE` members, and for a DM the other account;
- **own content**: a `Text` or `Call` node by my account exists in the room (reactions, pins and room events do not
  count, so reacting to a request does not move it);
- **others' content**: a `Text` or `Call` node by another account exists;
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
  content still appears in Friends → Pending (with a badge and a notification). Requests from accounts I declined or
  blocked do not.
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

- a hot `StateFlow` of relations: friends, incoming, outgoing, declined, blocked (accounts, with the state each way);
- suspend actions `request`, `withdraw`, `decline`, `removeFriend`, `block`, `unblock`, each answering with a sealed
  result (refusals such as an unknown or removed account, or the local account).

### 6.2 `RoomService` additions

- `directRoom(account)`: the pair's room id (`directRoomId`), whether or not anything exists yet. The GUI opens it;
  the first write through `MessagingService` or `FriendService` mints the genesis if this device has none (§3.2).
- The placement flags of §5.1 on the room details, and a lookup of existing group rooms with an exact `ACTIVE` member
  set (for the duplicate prompt, §7.5).
- Room creation keeps creating group rooms; `DIRECT` rooms come into being only through the first write to a pair.

### 6.3 Engine, fold, projection and data

- The engine: per-type genesis derivation and the `DIRECT` shape (§3.2); the outsider rule and the re-judgement of
  pre-genesis nodes when a `DIRECT` genesis lands (§3.4); a `DIRECT` genesis path beside `createRoom`, which mints a
  genesis only when none is stored.
- The room fold: the freeze (§3.3) and the `RelationSet` key (§4.2), a narrowing recorded through the existing
  fixpoint like every access key.
- The room projector's commit writes `room_relations` (room id, account id, state, cause node id) for `DIRECT` rooms,
  inside the same `RoomFoldStore` transaction. Owner: orchestrator; writer: the room fold through the room projector.
  Guide §4 gains the row in the same change.
- Friendship and the placement flags are queries over `rooms`, `room_members`, `room_relations` and `messages`, one
  statement per read (no query per room).
- The projection seats both accounts of a `DIRECT` room as `MEMBER` (§3.2).
- `RoomStateChange` reports relation changes so the service flows and the room list refresh.

### 6.4 Wire and API

- `RoomType.DIRECT` and `RelationSet` (kind 22) are new protocol values with codecs and round-trip tests. They live in
  DAG content and add no routing metadata, so no observability profile changes.
- `FriendService`, the placement flags and the new `RoomService` members join the GUI API (`PublicApiSurfaceTest`,
  [`gui-api.md`](gui-api.md)).

## 7. GUI

### 7.1 Entry points

- **Right-click** (and the profile card) on any account — space member list, message author, search result: Profile,
  Message, Add friend / Withdraw request / Accept / Remove friend, Block / Unblock.
- **Message** opens the pair's DM (§6.2).

### 7.2 Friends home

A home screen in the Discord shape, tabs **Online / All / Pending / Blocked**, and **Add friend**: a search over every
`ACTIVE` account on the network, each result offering Message and Add friend. Pending lists incoming requests (Accept,
Decline, Block) and outgoing ones (Withdraw).

### 7.3 Room list

Main lists the rooms §5.2 places there. **Message requests** (Others) and **Blocked** are separate views, each reached
from one entry with a count. A DM shows the other account's name and avatar and has no add-member action; its
place says to create a group room instead.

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

### 7.6 Block confirmation

The block prompt states the consequences: their DM and every group room they are in move to Blocked, they stop
showing in requests, and they can see that they are blocked.

## 8. Tests

- Codec round trips for `RoomType.DIRECT` and `RelationSet`, including unknown state values and extensions.
- `directRoomId`: symmetric in its arguments, distinct from genesis-derived ids, refuses a pair of one account.
- Engine: every malformed `DIRECT` genesis (three accounts, author outside the pair, wrong id, space id, owner,
  settings, bans) `REJECTED`; a valid genesis by either side `VERIFIED`; two geneses in one room, and nodes on both
  roots merged by a later node; outsider nodes `REJECTED`, including orphans that arrived before the genesis and are
  re-judged when it lands; no genesis minted when one is stored.
- Fold: the freeze (every ignored event kind, a hacked `MemberAdd` included), `RelationSet` ignored outside `DIRECT`,
  the concurrency rule (`FRIEND` against a concurrent `BLOCKED` from two devices, in both canonical orders), two
  concurrent first requests ending in friendship. A fuzzer for the DM fold, paired with the existing fold fuzzers.
- The races of F-R5: two first messages from both sides, a stale device writing into a DM it has not synced — one
  conversation, every message rendered, on both sides.
- Two geneses in either canonical order: the same members, both `MEMBER`, the same relations.
- Placement flags (core): own content, others' content and own start, each from `Text` and `Call` only, one query for
  the whole room list.
- Placement (GUI): a decision table over every rule in §5.2, plus the transitions (reply, befriend, unfriend, friend
  joins a group, block, unblock, account removed); notifier, ringing, typing and media-on-click filters; the pickers'
  default list and exact-name match.
- Services: action results and refusals, Pending from a content-less DM.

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
  which only a handshake creates, and the handshake reopens the race. Replaced by rejecting outsiders (§3.4), which
  protects a DM better than an unguessable id protects an ordinary room.
- **A DM as a standalone room whose current members are exactly the pair.** A third account added by a modified client
  would change what the room is for both accounts. Replaced by the frozen `DIRECT` type (§3.3).
- **DIRECT derived from the genesis shape** (any standalone room created with two accounts). Needs no new wire value,
  but forbids two-person group rooms and re-folds existing rooms' member adds. Rejected; old rooms were test data.
- **A manual per-room "move to Main" / "hide".** Needs account-private synced state, and replying already moves a
  conversation. Rejected.

## 10. Open items

- The read-only-until-confirmed mechanism (§3.6): a prerequisite, designed and built on its own.
- A local "close DM" that hides a DM from Main without blocking.
- A DM with oneself ("notes to self"): not in v1; `directRoomId` refuses a pair of one account.
- Collapsing a blocked account's messages inside space rooms.
- Rate limiting rejected writes (the provenance bit, `room events.md` §7).
