# Friends, direct messages and room placement — design

Status: **design converged** (December 2026), not implemented. Landed behaviour moves into [`guide.md`](guide.md) and
the layer docs per the same-change rule.

Related: [`guide.md`](guide.md) (§4 data ownership, §8 not-done list), [`room events.md`](room%20events.md) (§2 the
room model, §12 statuses, access bits and the concurrency rule), [`spaces/spaces.md`](spaces/spaces.md) (the control
room's precedent for room-type-specific vocabulary), [`gui-api.md`](gui-api.md).

## 1. Goal and scope

YapYap's network is small and every device already knows every account, so friends are not a security boundary. They
are a filter on **what shows up by default**, modelled on Discord:

- search any account on the network, send a friend request, the other side accepts, declines or blocks;
- only friends are offered when creating a room;
- direct messages to anyone, friend or not, from their profile or a right-click on them;
- conversations nobody asked for go to a separate **Others** view (message requests) and move to the main list when
  you reply or become friends; blocked people's rooms go to a **Blocked** view.

Non-goals: hiding the friend graph from the two people involved (a block is visible to the blocked account, §4.5);
any effect on space rooms (spaces have their own consent: invite and join); a per-room manual "move to main" or
"hide" (decided against: replying is how a conversation moves, as in Discord).

Requirements on the data:

- **F-R1** Friendship is one fact per pair of accounts. It never diverges between the two accounts once both have
  synced the same rooms, and it is the same on every device of an account.
- **F-R2** No friend or block data on GLOBAL. GLOBAL is read by the whole network; relations stay between the two
  accounts, end-to-end encrypted.
- **F-R3** Reuse the room machinery: rooms, the room fold, sync. No new chain, no new transport traffic.
- **F-R4** A modified client that breaks the rules can at worst break its own conversations, never other pairs' state.

A new device learns its relations by syncing its DM rooms, like everything else; nothing faster is needed.

## 2. Model in one paragraph

A **DM** is a new room type, `RoomType.DIRECT`, fixed at genesis to exactly two accounts; its fold ignores every
membership and admin event, so it can never grow, shrink or be locked. Inside a DM each account holds one **relation
state** towards the other (`FRIEND`, `DECLINED`, `BLOCKED` or none), set by a new room event `RelationSet` that only
changes its author's own state. Two accounts are **friends** when both states are `FRIEND`. A pair may end up with
more than one DM (a race); exactly one is **canonical** by a deterministic rule, and only its relation states count.
Where a room is listed (Main, Others, Blocked, hidden) is a pure read-side function of its members, the relations, and
whether the local account took part — never stored, never replicated.

## 3. DIRECT rooms

### 3.1 Genesis

- `RoomCreated` with type `DIRECT` names exactly one member other than the author, no space id, no foreign owner, no
  bans, no settings. The genesis name is ignored; the GUI shows the other account's display name.
- A `DIRECT` genesis of any other shape is **malformed for its type**: the fold seats nothing, the room is never
  listed, never canonical, and its relation events are ignored. (Authenticity is unaffected: the node stays
  `VERIFIED` per the authenticity-only doctrine, `room events.md` §3.)
- Anyone may create a DM with anyone, exactly as anyone may create a standalone room today. Consent is handled by
  placement (§6), not by membership.

### 3.2 A DM is frozen

The fold of a `DIRECT` room applies **only** the genesis and `RelationSet`. Every other room event — `MemberAdd`,
`MemberRemove` (including self-leave and the owner handover), `MemberInvite`, `MemberJoin`, `MemberBan`,
`MemberUnban`, `AddAdmin`, `RemoveAdmin`, `SetAccess`, `SettingSet`, and the control vocabulary — is stored and
ignored, as the control vocabulary is in ordinary rooms today.

Consequences:

- Both accounts are `ACTIVE` for the room's whole life and hold `READ | WRITE | REACT | PIN`. The creator's owner slot
  exists in the fold's shadow state but grants nothing in a DM: neither side can ban, narrow, archive or lock the
  other out.
- **A DM cannot be left.** There is no leave action in the GUI for a DM; a conversation you do not want is handled by
  block (§4) or simply left unanswered in Others. A local "close DM" is an open item (§11).
- A modified client that adds a third account produces an event every honest device ignores (F-R4): nothing breaks,
  not even for the client that did it.
- No room events means no access boundaries in a DM: render and serve read the two `ACTIVE` rows only.

### 3.3 Existing rooms

`DIRECT` is a new wire value of the room type, so existing two-person rooms stay what their genesis says they are:
ordinary two-person group rooms (`TEXT_CHANNEL`). Nothing is rewritten — genesis bytes are fixed by their author and
the room id is their hash. Existing messages were test data; testers start new DMs. No store needs clearing; the
schema change is the new `room_relations` table (§7.3) and its migration.

## 4. Relations

### 4.1 The event

`RelationSet` (room event kind **22**) carries a state byte — `0` none, `1` `FRIEND`, `2` `DECLINED`, `3` `BLOCKED` —
and the optional `WireExtensions` block. Its subject is the author's account; it has no target (the target is the
DM's other member). An unknown state value reads as none, the narrowest meaning (no friendship, no block). It is
valid only in a well-formed `DIRECT` room and only from one of its two members; anywhere else (group rooms, space
rooms, malformed DMs) it is stored and ignored.

### 4.2 Per-author state and concurrency

Each account's state is its own access key, `(author, RELATION)`, judged with the existing rule of
[`room events.md`](room%20events.md) §12, "Concurrent narrowing beats widening":

- writing `FRIEND` is the only **widening**; every other write (`DECLINED`, `BLOCKED`, none) is a **narrowing**;
- a `FRIEND` write concurrent with an applied narrowing by the same account is void;
- sequential writes, and concurrent narrowings, apply last-writer-wins in canonical order.

Only devices of the same account can race on a key — the two accounts never write each other's state. So a phone
accepting while the desktop blocks ends blocked, on every device.

### 4.3 Friendship

| My state → them | Their state → me | Meaning                                                                 |
|-----------------|------------------|-------------------------------------------------------------------------|
| `FRIEND`        | `FRIEND`         | **friends**                                                             |
| `FRIEND`        | none             | my outgoing request                                                     |
| none            | `FRIEND`         | their incoming request                                                  |
| `FRIEND`        | `DECLINED`       | they declined; I keep seeing my request as pending                      |
| any             | `BLOCKED`        | they blocked me; my GUI shows it (§4.5)                                 |
| `BLOCKED`       | any              | I blocked them                                                          |
| `DECLINED`      | `FRIEND`         | I declined them; their requests stay hidden from my incoming list       |

Only the canonical DM's states count (§5). No canonical DM, or no states in it: strangers.

### 4.4 Actions

| Action                   | Writes (my state)                                   |
|--------------------------|-----------------------------------------------------|
| Add friend / accept      | `FRIEND`                                            |
| Withdraw request         | none                                                |
| Remove friend            | none                                                |
| Decline                  | `DECLINED`                                          |
| Block                    | `BLOCKED`                                           |
| Unblock                  | none                                                |

- Sending a request to someone whose request to me is pending is an accept: both states become `FRIEND`.
- A decline is sticky on my side: if they withdraw and request again, my `DECLINED` still hides it. Only I change it,
  by adding them myself (which makes us friends if their request stands) or by blocking.
- Writing goes to the canonical DM; with no DM yet, the device creates one (`DIRECT` genesis, then `RelationSet`). A
  request alone carries no message, so on the other side the DM stays hidden and the request shows only in the
  Pending view (§6.4).

### 4.5 What is visible

Relation states live inside a DM: end-to-end encrypted to its two accounts, invisible to everyone else (F-R2). The
other account necessarily holds my state, including a block or a decline, and the GUI shows it as it is ("blocked",
"declined") — the information is already on their device.

## 5. The canonical DM

### 5.1 Rule

For a pair of accounts, the **DM set** is every well-formed `DIRECT` room whose two members are that pair. The
**canonical DM** is:

1. the DM with the lowest room id among those holding at least one applied `RelationSet`; else
2. the DM with the lowest room id.

The rule is a function of the synced rooms alone, so every device that has synced the same rooms agrees. One
internal resolver implements it; `FriendService` and `RoomService` both read through it.

Rule 1 matters: picking the lowest id regardless of relation events would let a DM that sorts lower, and that a
device had not synced yet, take over and reset an established friendship to "strangers" (F-R1).

### 5.2 How more than one DM arises

Normally never: "Message" and every relation action open the canonical DM, and create one only when the set is empty.
A second DM appears only in a race — both accounts creating a DM before either has synced the other's (two first
messages, two first requests), or a modified client.

### 5.3 Carrying relation state over

When the canonical DM changes, relation states written in the losing DM would silently stop counting. Each device
therefore runs one rule, for its own account only:

> If my account has no relation state in the pair's canonical DM, and it has a state other than none in another DM of
> the pair, write that state into the canonical DM (from the lowest-id such DM if there are several).

Every device of the account writes the same value, so duplicates are harmless. Cases it covers:

- **Concurrent first requests.** A requests in DM X, B requests in DM Y, Y sorts lower. Y is canonical (both hold
  relation events; Y is lower). A has no state in Y, has `FRIEND` in X, so A's device writes `FRIEND` into Y: they are
  friends with no extra click.
- A decline or a block that landed in the losing DM is carried the same way.

### 5.4 The losing DM

A DM that is not canonical stays — its messages are signed by their authors and cannot be moved, and a DM cannot be
left (§3.2) — but steps aside:

- placement `SUPERSEDED` (§6): not listed; opened read-only through a link in the canonical DM's header ("Earlier
  messages in another conversation");
- the composer, "Message", calls and relation actions always target the canonical DM; `MessagingService` refuses a
  send to a superseded DM with a typed refusal, so a stale screen cannot write there;
- a message sent into it during the race is delivered normally and is readable through the link.

A single timeline merging every DM of a pair is an open item (§11).

## 6. Placement

### 6.1 Values

`RoomPlacement` is a field of the room details the core already serves:

| Value        | Shown                                                                                   |
|--------------|-----------------------------------------------------------------------------------------|
| `MAIN`       | the main room list                                                                      |
| `OTHERS`     | the Others view (message requests), behind one entry with a count                       |
| `BLOCKED`    | the Blocked view                                                                        |
| `HIDDEN`     | nowhere (a DM nobody has written in that I did not create)                              |
| `SUPERSEDED` | nowhere; read-only through the canonical DM's link (§5.4)                               |

It is computed when read, from data every device of the account agrees on, and never stored or sent.

### 6.2 Inputs

- the room's type and its `ACTIVE` members;
- relations (§4.3), from the canonical DMs;
- **content**: a `Text` or `Call` node by anyone (reactions, pins and room events are not content);
- **engaged**: my account created the room, joined it by `MemberJoin`, or authored a `Text` or `Call` node in it.
  Reactions do not engage, so reacting to a request does not move it. Engagement is a fact about the DAG, so all my
  devices agree.

### 6.3 Rules (first match wins)

**Space rooms and control rooms**: placement is always `MAIN` (control rooms stay unlisted as today). Friends and
blocks do not affect them in v1.

**Rooms I am not `ACTIVE` in**: unlisted, as today.

**DIRECT room** with account X:

1. not canonical → `SUPERSEDED`
2. I blocked X → `BLOCKED`
3. no content and I did not create it → `HIDDEN`
4. engaged, or X is a friend → `MAIN`
5. otherwise → `OTHERS`

**Group room** (any other standalone room, listed even with no content):

1. any other `ACTIVE` member is someone I blocked → `BLOCKED` (always, even if I am engaged: blocking is a conscious
   choice, and the block confirmation says so)
2. engaged, or any other `ACTIVE` member is a friend → `MAIN`
3. otherwise → `OTHERS`

Placement changes with its inputs: a reply or a new friendship moves a room to Main; a friend joining a group moves it
to Main; removing a friend drops an un-engaged DM back to Others (an engaged one stays); unblocking returns rooms to
wherever the other rules put them.

### 6.4 Requests, notifications, calls

- **Pending view.** Friend requests are read from relations, never from placement: an incoming request whose DM has no
  content still appears in Friends → Pending (with a badge and a notification). Requests from accounts I declined or
  blocked do not.
- **Notifications** follow placement: `MAIN` as today; `OTHERS` no toast or sound, only the count on the Others
  entry; `BLOCKED`, `HIDDEN` and `SUPERSEDED` nothing (the notifier and the taskbar badge both).
- **Calls** ring only in `MAIN` rooms. Call presence in other rooms is still shown inside the room.
- **Space offers** from an inviter I blocked are hidden from the offer inbox's GUI list.

## 7. Core

### 7.1 `FriendService` (`runtime.friends`)

A new runtime service, one concern like `SpaceService`:

- a hot `StateFlow` of relations: friends, incoming, outgoing, declined, blocked (accounts, with the state each way);
- suspend actions `request`, `withdraw`, `decline`, `removeFriend`, `block`, `unblock`, each answering with a sealed
  result (refusals such as an unknown or removed account, or the local account);
- in its own `start()`, the carry-over rule (§5.3), driven by room state changes of `DIRECT` rooms.

### 7.2 `RoomService` additions

- `openDirectRoom(account)`: the canonical DM, created if the DM set is empty.
- `RoomPlacement` on the room details, and a lookup of existing conversations with an exact member set (for the
  duplicate prompt, §8.4).
- Room creation keeps creating group rooms; `DIRECT` rooms are created only through `openDirectRoom` and relation
  actions.

### 7.3 Fold, projection and data

- The room fold gains the `DIRECT` shape check and freeze (§3) and the `RelationSet` key (§4.2), a narrowing recorded
  through the existing fixpoint like every access key.
- The room projector's commit writes `room_relations` (room id, account id, state, cause node id) for `DIRECT` rooms,
  inside the same `RoomFoldStore` transaction. Owner: orchestrator; writer: the room fold through the room projector.
  Guide §4 gains the row in the same change.
- Friendship and placement are queries over `rooms`, `room_members`, `room_relations` and `messages`, one statement per
  read (no query per room).
- `RoomStateChange` reports relation changes so the service flows and the room list refresh.

### 7.4 Wire and API

- `RoomType.DIRECT` and `RelationSet` (kind 22) are new protocol values with codecs and round-trip tests. They live in
  DAG content and add no routing metadata, so no observability profile changes.
- `FriendService`, `RoomPlacement` and the new `RoomService` members join the GUI API (`PublicApiSurfaceTest`,
  [`gui-api.md`](gui-api.md)).

## 8. GUI

### 8.1 Entry points

- **Right-click** (and the profile card) on any account — space member list, message author, search result: Profile,
  Message, Add friend / Withdraw request / Accept / Remove friend, Block / Unblock.
- **Message** opens the canonical DM (§7.2), never a new one.

### 8.2 Friends home

A home screen in the Discord shape, tabs **Online / All / Pending / Blocked**, and **Add friend**: a search over every
`ACTIVE` account on the network, each result offering Message and Add friend. Pending lists incoming requests (Accept,
Decline, Block) and outgoing ones (Withdraw).

### 8.3 Room list

Main lists `MAIN` rooms. **Message requests** (Others) and **Blocked** are separate views, each reached from one entry
with a count. A DM shows the other account's name and avatar. The canonical DM's header links to superseded DMs.

### 8.4 Creating rooms

- The create-room dialog offers **friends only**. It always creates a group room; DMs come from Message.
- When the chosen members exactly match an existing conversation — one account with a DM, or a group room with that
  exact `ACTIVE` member set — the dialog asks: "A conversation with this account already exists, are you sure?"
  **Show** opens it (the canonical DM, or the most recently active matching room), **Cancel** closes the prompt,
  **Yes** creates the group room anyway (a two-person group room can grow later; a DM cannot).
- A DM has no add-member action; its place says to create a group room instead.

### 8.5 Block confirmation

The block prompt states the consequences: their DM and every group room they are in move to Blocked, they stop
showing in requests, and they can see that they are blocked.

## 9. Tests

- Codec round trips for `RoomType.DIRECT` and `RelationSet`, including unknown state values and extensions.
- Fold: `DIRECT` shape check (every malformed genesis), the freeze (every ignored event kind, including a hacked
  `MemberAdd`), `RelationSet` authorization (non-member, group room, space room), and the concurrency rule (`FRIEND`
  vs concurrent `BLOCKED` from two devices, in both canonical orders). A fuzzer for the DM fold, paired with the
  existing fold fuzzers.
- Canonical DM: rule 1 vs rule 2, a lower DM arriving late with and without relation events, the concurrent-requests
  race ending in friendship through carry-over, carry-over of a decline and a block, idempotent carry-over from two
  devices.
- Placement: a decision table over every rule in §6.3, plus the transitions (reply, befriend, unfriend, friend joins a
  group, block, unblock).
- Services: action results and refusals, Pending from a content-less DM, notifier and ringing filters.

## 10. Alternatives considered

- **Relation edges on GLOBAL** (a self-subject event like `UpdateAccountMetadata`). Simplest to order, but publishes
  every friendship, decline and block to the whole network and adds traffic to GLOBAL (F-R2). Rejected.
- **Friend markers in any shared room** (an invite and an accept anywhere the two meet). Friendship would depend on
  several DAGs with no shared order, so an accept in one room and an unfriend in another have no defined winner, and a
  device that synced only one of them disagrees (F-R1). Leaving rooms and group rooms would each need extra rules.
  Rejected.
- **Canonical DM by lowest id alone.** A lower DM syncing late would take over and reset the friendship. Replaced by
  §5.1 rule 1.
- **A DM as a standalone room whose current members are exactly the pair.** A third account added by a modified client
  would stop the room counting and reset the friendship for both, not only the modifier. Replaced by the frozen
  `DIRECT` type (§3.2).
- **DIRECT derived from the genesis shape** (any standalone room created with two accounts). Needs no new wire value
  and covers old rooms, but forbids two-person group rooms and re-folds existing rooms' member adds. Rejected for the
  explicit type; old rooms were test data.
- **Copying messages from a losing DM into the canonical one.** A device can only re-sign its own account's messages,
  so half the conversation, and the replies and reactions pointing at the originals, would stay behind. Rejected for
  the read-only superseded DM (§5.4).
- **A manual per-room "move to Main" / "hide".** Needs account-private synced state, and replying already moves a
  conversation. Rejected.

## 11. Open items

- One merged timeline across every DM of a pair (message windows over several room ids).
- A local "close DM" that hides a DM from Main without blocking.
- Collapsing a blocked account's messages inside space rooms.
