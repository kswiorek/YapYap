# Friends and DMs: pragmatic review

Scope: `git diff master...HEAD` on branch `friends` (friends 1 to 7, 141 files, +7.8k/−0.8k lines, about half of it tests).
Spec: `docs/modules/friends/friends.md`. Project scale: a pre-release messenger for 20 to 40 trusted people. The standards
favour correctness and simplicity over scale.

The review looks for duplication, odd special cases, wrappers that add nothing, code that does not fit the rest of the
codebase, and places where the design itself is more complicated than it needs to be. It does not check the code
against the letter of the spec.

## 1. Executive summary

**Status: mostly appropriate, with a few overgrown corners.** The core reuses the existing machinery well. The DM is
a room type, the relation is folded in the room fold, the narrowing and widening keys come from the existing
fixpoint, a block is a `REMOVED` row, and there is no new chain or traffic. That is the right shape for this
codebase. The complexity that remains comes from three places:

1. **Design surface beyond the need**: the `REJECTED` state with its cooldown, its "request rejected" notice and its
   dismiss state; `NONE` meaning three different things; the phantom DM that the GUI can open before anything is
   stored.
2. **One likely bug**: the placement flags ride a room list that only refreshes on fold changes, so a reply probably
   does not move a room from Others to Main until something else commits.
3. **GUI duplication**: the relation action is rendered three times, strings are duplicated, a second long-press
   modifier and a second date formatter were added, and `RoomListView` mirrors `RoomPlacement`.

| Severity | Count |
|----------|-------|
| Critical | 0     |
| High     | 3     |
| Medium   | 11    |
| Low      | 12    |

## 2. Complexity assessment

- **Project scale**: early stage, pre-release. A small trusted network with no servers.
- **Core**: Medium complexity, and appropriate. The new types (`DirectRooms`, `DirectPair`, `RelationValue`,
  `PairRelation`, `DirectStanding`, `RoomContentFlags`, `VisibilityScope.Except`, `AccessKey.Relation` and
  `AccessKey.Block`, `RoomStateChange.RelationChanged`) each have one job. The heaviest additions are the three silent-block
  exceptions in sync and the genesis mint that is spread over four write paths.
- **GUI**: Medium. The placement logic itself (`RoomPlacement.kt`, 69 lines) is pure and tidy. The extra weight is in
  the action and menu surface: `AccountActions` with its nine lambdas, three renderings of the same relation option,
  and a parallel rejected and seen bookkeeping in the preferences.
- **Tests**: a good fit. The doubles are hand-written, as the standards require. `RoomFixtures` and `FakeFriendService`
  are small. `DefaultFriendServiceTest` (637 lines) is long but table-like.

## 3. Key issues

Each finding gives the location, what is wrong, why it matters here, the fix, the severity, and the size of the fix:
**S** = small and local; **D** = a structural or design change that needs the owner's decision.

### High

**H1. The placement flags probably go stale: a reply does not move a room to Main.** (S, but verify first)
- `core/.../runtime/room/DefaultRoomService.kt:68-93` (start), `:117` (`contentFlags`).
- `ownContent`, `othersContent` and `ownStart` are computed in `refreshRooms()`. That runs only on
  `projector.stateChanges`, on UNSUPPORTED ingests and on verdict changes. A plain `Text` or `Call` folds to no
  `RoomStateChange` (`RoomEventProjector.kt:740-765` emits only on member, access, space, relation or pin changes).
  The GUI's `previewTick` (`RoomsController.kt:133`) re-reads the previews, but it reuses the same stale
  `RoomDetails`. So after my first reply in an Others DM, the room stays in Others. A stranger's text that lands after
  its genesis was folded stays HIDDEN until some unrelated commit. The tests only read `room()` or the start snapshot
  (`DefaultRoomServiceTest.kt:~595-680`), so nothing catches this.
- Fix: also refresh on `pipeline.ingestResults` and on local sends whose payload is `Text` or `Call`. It is enough to
  refresh when the room's cached flag is still false, because the flags only ever go from false to true. Add a test
  that sends a `Text` after `start` and checks `rooms.value`.

**H2. `REJECTED`, the cooldown and the "request rejected" notice cost far more than they buy.** (D)
- Spread over `RoomFold.kt:~740-772` (`befriend` carries `rejectedAt` through the next request; `decline` builds
  REJECTED), `RoomRepository.kt:65-94` (`RelationState.REJECTED`, `PairRelation.rejectedAt`), the `room_relations.rejected_at`
  column, `OrchestratorConfig.friendRequestCooldown`, `DefaultFriendService.kt:70-118` (`withinCooldown` plus a
  second cooldown computation in `request`), `FriendRefusal.COOLDOWN`, `Relations.rejected`, the GUI's
  `RejectedRequest`, `RelationOption.AddFriendLater`, `rejectionKey`, `FriendsController.dismissRejection` with
  `DISMISSED_CAP`, `UiPreferences.dismissedRejections` and a self-room TODO, the Rejected section of Pending, and about
  6 strings.
- Why it is a problem: the mechanism guards against one account pestering another with requests, in a network of 20
  to 40 trusted people where **Block already solves that**. It also adds a fourth base state to the state machine
  (four extra rows in the §4.2 table), a timestamp that must survive across state transitions, and device-local
  dismiss state, which the spec itself flags as waiting for the self room.
- Simpler design: **Decline returns the pair to none.** The requester's outgoing request disappears, as a withdrawal
  does. Nothing is remembered, there is no cooldown and no notice. Anyone who keeps asking gets blocked.

  ```
  before: Y requested --X DECLINED--> X rejected Y (requester, rejectedAt kept through the next request, cooldown)
  after:  Y requested --X DECLINED--> none
  ```

  The `DECLINED` value can stay as a narrowing on the relation key, so an accept that races a decline is still void.
  It just lands in NONE. This removes the REJECTED state, one column, one config field, one refusal, one
  `Relations` field, the GUI's rejected list, a preference and its cap. Rough impact: 200 to 300 lines of production
  code plus their tests.

**H3. The relation action is mapped to a UI control three times.** (S)
- `AccountActions.kt:95-120` (`ContextMenuItem`), `UserProfileModal.kt:80-133` (`YapButton`), and
  `FriendsHome.kt:331-356` (`RelationButton`, an `ActionButton`). Each one switches over `RelationOption`, and each
  repeats the label, the icon, the `enabled = !readOnly` rule and the controller call. Block and Unblock are repeated
  the same way. They already differ: the menu says "Accept friend request" while FriendsHome says "Accept", and the
  profile has icons while FriendsHome has none.
- Fix: one function `relationItems(account, actions): List<ContextMenuItem>`, which `accountMenuItems` already almost
  is. The profile and the Add friend rows render those items as buttons, through a small
  `ContextMenuItem -> YapButton` renderer. `RelationOption` can then go away, or stay as the internal input of that one
  function.

### Medium

**M1. `NONE` means withdraw, remove friend and unblock, and an ancestry lookup tells them apart.** (D, a wire change;
pre-fleet changes are allowed)
- `RoomFold.kt:681-684`: `NONE -> when { !seenGrant(AccessKey.Block(author), node.id) -> unblock(...); !blocked -> dropRelation(...) }`.
- `RoomEventPayload.kt:992`: an unknown value "reads as NONE, the narrowest meaning". That is false when the author's
  block is on, because then NONE is an unblock, which is a **widening**. So a future value that this version does not
  know can lift a block.
- Fix: add a value `UNBLOCK` (4). An unblock is then simply the widening on `AccessKey.Block`, no `seenGrant` lookup is
  needed, NONE is a pure narrowing of the relation, and "unknown reads as NONE" becomes true. `FriendService.unblock`
  writes `UNBLOCK`.

**M2. The DM genesis is minted from four write paths, one of them inside a `refuse*` check.** (D)
- `DefaultMessagingService.kt:642-647` (`refuseContent` mints, folds and broadcasts a genesis before it checks
  access, for text, reactions and pins), `DefaultCallService.kt:295-300`, `RoomEventProjector.publishRelation:520`,
  and, on the read side, the phantom DM: `DefaultRoomService.unwrittenDirectRoom:152-171`, `RoomsController.itemFor:143`
  and the `unlistedDm` `LaunchedEffect` in `MainShell.kt:324-338`.
- Why it is a problem: a write hook spread over the services, a "refuse" function with a network side effect, and
  a synthetic `RoomDetails` with its own GUI path. All of that exists only so a DM can be opened before it exists.
- Simpler design: **mint on open.** `RoomService.openDirect(account): RoomId` calls `ensureDirectRoom` and returns the
  id. The GUI's "Message" calls it, then selects the room, which is now in the list as HIDDEN until someone writes.
  Messaging and calls no longer need the hook. `FriendService` keeps it, inside `publishRelation`, which already has
  it. `unwrittenDirectRoom`, `itemFor`, `unlistedDm` and `directRoom` go away.
- Cost: opening a DM without writing leaves a content-less genesis on both sides. Placement keeps such a DM hidden,
  and it is the same node the first write would mint anyway. A provisional device gets `NotReady` on open, as it
  would on its first write.
- If the owner keeps write-time minting, at least move the hook out of `refuseContent` into the send paths
  themselves, and do not mint for reactions and pins: a reaction cannot be the first write to a DM, because there is
  nothing to react to.

**M3. "The block node and its descendants" is computed three ways.** (S)
- `RoomVisibility.kt:63` (`isAncestorOrSelf` per message), `DefaultSyncPayloadProvider.kt:46-48`
  (`findDescendantsOrSelf`, loaded into a set), `Message.sq:506-525` (`selectRoomFrontierExcluding`, its own recursive
  CTE), plus `selectDescendantsOrSelf` at `Message.sq:845`.
- `selectRoomFrontierExcluding` is a copy of `selectRoomFrontier` (`Message.sq:490`) with one filter added. The
  codebase already has an established way to do this: `selectAncestorClosure` takes a nullable `:excluded` ("nothing
  for NULL").
- Fix: drop `selectRoomFrontierExcluding` and give `selectRoomFrontier` a nullable `:excluded`, or compute the frontier
  in Kotlin over `findDescendantsOrSelf`. The fake already does the latter (`Repositories.kt` `frontierWithout`).

**M4. The frontier provider bolts the DM onto the room list after the fact.** (S)
- `DefaultFrontierSnapshotProvider.kt:30-41`: it takes `MAX_PING_ROOMS` from the shared rooms, adds one extra room
  through `directRooms.roomWith` plus `visibility.scope`, then applies `take(MAX_PING_ROOMS)` again. It also needs two
  new constructor dependencies.
- Fix: select the rooms with one rule, using `visibility.scope(room, account)`. `All` gives `findRoomFrontier`,
  `Except` gives the frontier without the block node, anything else gives no frontier. Feed it the shared rooms plus
  the DMs where the account's row is `REMOVED`, for example through a `roomsOfAccount` variant that includes a DM's
  removed row. Then `DirectRooms` leaves this class.

**M5. `DefaultDirectRooms` reads every account id on every lookup and maintains the cache incrementally.** (S)
- `DirectRooms.kt:39-67`. `pairOf` runs `getAllAccountIds()`, which is a database read, for **every** ingested node
  (`DefaultDagEngine.structuralCheck:491`), every send, react, pin and call join (through `ensureDirectRoom`), and
  every DM row of every room-list refresh (`DefaultRoomService.kt:199`). The refresh merges new pairs into the old
  ones and prunes them, which is an optimisation of about 800 hashes that happen once per account change.
- Fix: rebuild the whole map when the account set differs: one loop, about 10 fewer lines. Better, refresh on
  `globalEvents.stateChanges`, which fits "components subscribe to their own inputs". A stale directory is harmless by
  design (§3.5): a miss is judged as an ordinary node. `DefaultRoomService.kt:199` should not ask the directory at all
  (see L1).

**M6. `contentFlags` aggregates the whole `messages` table on every room-list refresh.** (S)
- `Message.sq:544-558` (`selectRoomContentFlags`: `GROUP BY room_id` over every non-GLOBAL message), called from
  `refreshRooms`, which runs on every fold change in any room. It replaced `selectHasUnsupportedInRoom`, a single
  `EXISTS` query.
- Fix: one statement over `rooms` with an `EXISTS` subquery per flag. These use
  `messages_room_payload_order_idx (room_id, payload_type, ...)` and stop at the first match. That is still one query
  for the list, as §6.4 asks, and it no longer grows with the size of the history.

**M7. `AccountActions` is a lambda bag that mirrors `FriendsController`.** (S)
- `AccountActions.kt:59-69`: nine lambdas. `onRequest`, `onWithdraw`, `onRemoveFriend` and `onUnblock` are
  `friendsController::x` one-to-one (`MainShell.kt:443-455`). It also carries a `Relations` snapshot that the
  controller already exposes. FriendsHome bypasses it and takes `controller` and `relations` directly, so the two
  surfaces reach the same actions in two different ways.
- Fix: `AccountActions(friends: FriendsController, localId, onProfile, onMessage, onBlock)`. Only the three lambdas
  the shell owns (dialogs and navigation) stay lambdas. The relations come from `friends.relations`. FriendsHome uses
  the same object.

**M8. `RoomListView` duplicates `RoomPlacement`.** (S)
- `RoomList.kt:92`: `enum class RoomListView { Main, Requests, Blocked }` is `RoomPlacement` without `HIDDEN`. Because
  of it, `MainShell.kt:299-303, 783-790` computes three lists and runs a `when` to pick one, and `RoomList.kt` runs
  `if (view == Requests) A else B` three times for the title, hint and empty strings.
- Fix: hold `var view by remember { mutableStateOf(RoomPlacement.MAIN) }`, pass `listedIn(allItems, view)`, compute
  the counts with `allItems.count { it.placement == X }`, and put the title, hint and empty string resources on a
  small map or `when` in one place. Also rename OTHERS or "Requests" so the code and the UI use one word for it.

**M9. `FriendRequestNotifier` re-implements the notifier's audibility rule and the seen rule.** (S)
- `FriendRequestNotifier.kt:57,65-77` versus `MessageNotifier.kt:72-95` (`desktopNotifications && (!focused || notifyWhenFocused)`,
  play the sound, then `sink.notify(..., silent = !sound)`), and versus `FriendsListing.unseenRequestCount:61`, which
  repeats the seen comparison (`seen[id] != sentAt.millis`).
- Fix: extract `notifyAudible(prefs, focused)` and `raise(sink, sound, prefs, room, title, body)` once in the
  notifier package, and an `isUnseen(request, seen)` helper that both places use.

**M10. The preference bookkeeping uses two encodings, and one of them grows without limit.** (S, and it disappears
with H2)
- `UiPreferences.kt:44-46`: `dismissedRejections: List<String>` with a string key `"id:millis"` and a cap of 256
  (`FriendsController.kt:56,77`), next to `seenFriendRequests: Map<String, Long>`, which is never pruned.
- Fix: if H2 is not taken, use `Map<String, Long>` for both, and prune both to the accounts that are currently
  incoming or rejected whenever they are written.

**M11. The relation-changed signal has a first-commit special case that is redundant.** (S)
- `RoomEventProjector.kt:750-752`: `if (output.relation != null && output.relation != PairRelation.NONE && trigger != BOOT_TRIGGER)`.
  The first commit already emits `RoomCommitted`, and `FriendService` refreshes on **every** state change
  (`DefaultFriendService.kt:55-58`). Both consumers that handle `RelationChanged` by name map it to `Unit`
  (`DefaultMessagingService.kt:193`, `DefaultCallService.kt:646`).
- Fix: drop the first-commit branch and keep only `prev.relation != output.relation`. `PairRelation.cause` and the
  `cause_node_id` column are read nowhere except by this equality check (see L6).

### Low

**L1.** `DefaultRoomService.kt:199` derives `directAccount` from `directRooms.pairOf(roomId)`, a database read for
every DM in the list. The fold always seats both accounts, so use
`memberRows.first { it.accountId != local }.accountId`. (S)

**L2.** The "a pair needs two distinct accounts" check appears in five places: `DirectPair.init`,
`directDerivationBytes`, `ensureDirectGenesis`, `DirectRooms.roomWith`'s null, and `isValidDirectGenesis`'s
`members[0] == members[1]`. Keep `DirectPair.init` and the byte-level check. The others can rely on them or call
`DirectPair(...)`. (S)

**L3.** `DirectRooms.roomWith` (`DirectRooms.kt:47`) does not use the directory. It is
`RoomIds.directRoomId(crypto, local, other)`. Having it on the interface forces `NoDirectRooms.roomWith` to return
null, which callers read as "local account", a different meaning. Make it a plain function, or a method of the room
service. (S)

**L4.** `DefaultFriendService.act:161` reads every DM's standing to find one. Add a `directStanding(local, roomId)`
query, or check against `relations.value` for the pre-checks. The pre-checks also repeat the cooldown arithmetic of
`refresh`. With H2 that arithmetic is gone. (S)

**L5.** `RoomFold.onDirectGenesis:259` rechecks the shape (`accounts.size != 2`) that the engine has already rejected,
and `onRelationSet:675-676` checks `isDirect` and `author !in pair`, which the freeze and the outsider rule already
guarantee. The fold keeps a few defensive checks elsewhere, so this is acceptable, but `author !in pair` cannot happen
after `structuralCheck`. (S)

**L6.** `room_relations.cause_node_id` (`7.sqm`, `Room.sq`) is written and never read back for any decision. Drop it
unless the owner wants it for debugging. `requested_at` is used only to sort incoming requests and, with H2, would
stay only for that. (S)

**L7.** `dateText` (`AccountActions.kt:75`) and the string `friends_date` duplicate `chat_date` and the date branch of
`MessageGroup.kt:146-153`. Move one `dateText(Instant)` into `TimeFormat.kt` and reuse `chat_date`. (S)

**L8.** A second private `Modifier.onTouchLongPress` (`AccountActions.kt:196`) is a simplified copy of the one in
`MessageRow.kt:546`. Put a shared one next to `onSecondaryPress` in `SecondaryClick.kt`. (S)

**L9.** Duplicate strings (`strings_friends.xml`, `strings_copy.xml`):
- `refusal_direct_room` and `room_dm_create_group` have identical text;
- `account_message` and `friends_message`;
- `account_block`, `friends_block` and `block_confirm`;
- `account_unblock`, `friends_unblock` and `chat_unblock`;
- `account_remove_friend` and `friends_remove`;
- `account_add_friend` and `friends_add`;
- `account_add_friend_later` and `friends_add_later` differ only in their parentheses.

Keep one of each. H3 removes most of the reasons for having two. (S)

**L10.** The filter for an eligible account (`status == ACTIVE && !isLocal`), the name match and the
`sortedBy { displayName.lowercase() }` are repeated in `pickerCandidates` (`AccountPicking.kt:22`), `searchAccounts`
(`FriendsListing.kt:86`) and `friendsListing` (`:43-58`). `searchAccounts` equals `pickerCandidates(accounts,
allIds, query)` with an empty result for a blank query. Extract an `eligible()` helper and one comparator. (S)

**L11.** "Is a group room" has two definitions: `type != DIRECT` in `RightPanel.kt:83` and `RoomList.kt:303`, and
`TEXT_CHANNEL || VOICE_CHANNEL` in `RoomPlacement.kt:35` and `DuplicateConversation.kt:25`. Pick one. (S)

**L12.** `MessageText.kt:51-52` runs `EmbedExtractor.extract(item.text)` for every text message, even where the
media gate is off. The result is only needed when `LocalLoadMediaOnClick` is true, so compute `hasMedia` inside
`MediaGate`, behind that flag. (S)

## 4. Developer experience

- **Good**: the placement logic, the picker and the duplicate-conversation check are pure functions with
  table-driven tests. `FriendService` follows the shape of `SpaceService` (a `start`/`stop` collector, `Outcome` with
  an enum refusal). The fold changes stay inside the existing walk and use its key machinery.
- **Friction**: to follow "what happens when I click Message" you have to read `openDirect`, then
  `RoomService.directRoom`, then the `unlistedDm` effect, then `room()`, which synthesizes details, then `itemFor`,
  then the first write in `refuseContent`, which mints. M2 collapses that to open, then select.
- **Friction**: changing a relation action's text or icon takes three edits (H3) and up to two string keys each (L9).
- **Friction**: the silent block's behaviour is spread over `RoomVisibility`, the payload provider, the frontier
  provider and `rePushRemoval`, each with its own `type == DIRECT` check. M3 and M4 shrink that to one scope type
  with one way of computing it.

## 5. Requirements alignment

- What was built matches the spec closely; nothing was found that the spec does not cover. The spec's own fallback
  for the picker (friends only, if adding Main-list members got tangled) was not needed, and the picker stays small.
- **Requirement inflation in the design** (not in the code):
  - the rejection and cooldown system (H2);
  - the phantom DM before the first write (M2);
  - a block that is silent at the frontier level (M4). It is defensible, but it accounts for most of the sync special
    cases. Keep it if silence matters to the owner; the cost is now known.
- Space offers from blocked inviters (`SpaceOffers.kt`, 8 lines) are a one-line filter in its own file. Folding it
  into `SpacesController` or `MainShell` would be fine too. (Low)

## 6. Context consistency

- **Removed cleanly**: `isGroup`, `secondaryClick`, `StubPage`, `Capabilities.friends` and `hasUnsupported` were all
  deleted rather than left to rot.
- **Not consistent**:
  - two long-press modifiers (L8);
  - two date formatters (L7);
  - two definitions of a group room (L11);
  - two preference encodings (M10);
  - "Others" in the code against "Requests" in the UI (M8);
  - `JoinRefusal.NOT_READY` added in calls while messaging maps the same `DagException` to `historyIncomplete`, so the
    same cause is worded differently in different places (Low).
- **Unused code**: `PairRelation.cause` and `room_relations.cause_node_id` are only compared for equality (L6).
  `RoomStateChange.RelationChanged` is never handled by name; it only triggers refreshes (M11).
- **Tests**: `FileRequestFakes.FakeRoomRepository.roomOf` had to gain behaviour because `RoomVisibility.scope` now
  reads `roomOf` on every non-`ACTIVE` lookup. That is acceptable. The core's fake `findDescendantsOrSelf` is a
  fixpoint loop over every parent edge, which is fine at test scale. No over-large doubles were found.

## 7. Top 3 recommended simplifications

1. **Fix H1 and add the missing test.** Refresh the room flags when `Text` or `Call` content lands or is sent. This is
   the one finding that is user-visible. About 15 lines plus 1 test.
2. **Drop REJECTED and the cooldown (H2), and add `UNBLOCK` (M1).** This is one design change to §4.2 and §4.4: the
   state machine shrinks to none, requested and friends plus one block per account, NONE stops being overloaded, and
   the GUI loses its rejected bookkeeping. About 250 to 350 lines removed across core, GUI and tests; a pre-fleet wire
   change; owner decision.
3. **Mint on open (M2), and merge the relation UI (H3, M7, L9).** "Message" becomes one call. The phantom
   `RoomDetails`, `itemFor`, `unlistedDm` and the hooks in messaging and calls go away, and the relation actions get
   one renderer. About 150 lines removed; M2 needs an owner decision, the rest is local.

## 8. Summary statistics (estimates)

| Metric                                   | Now | After top 3 |
|------------------------------------------|-----|-------------|
| Base relation states                     | 4   | 3           |
| Meanings of the wire value `NONE`        | 3   | 2           |
| Places that mint a DM genesis            | 4   | 2           |
| Renderings of the relation action        | 3   | 1           |
| Preference fields for friends            | 2   | 1           |
| Implementations of "block descendants"   | 3   | 1 (with M3) |
| Duplicate string resources               | ~10 | ~0          |

## 9. Conclusion

The core architecture of the feature is sound and fits the codebase. Reusing the room fold, the narrowing keys and
the removal machinery is the right choice, and the rejected alternatives in §9 of the spec were rejected for good
reasons. The work left is:

- **Must**: H1, the stale placement flags. Small.
- **Should (owner decision)**: H2 (no REJECTED and no cooldown), M1 (`UNBLOCK`), M2 (mint on open). Each one
  simplifies the design itself; together they are about 1 to 2 days including the doc updates.
- **Should (local)**: H3, M3 to M9 and M11. About 1 day of mechanical cleanup.
- **Could**: the Low items, opportunistically.

## 10. Outcome of the owner decisions (December 2026)

- **H2**: taken in part. The fold has no `REJECTED` state and no `rejected_at`; a decline returns the pair to none.
  The decline times are read from the DM's `RelationSet` nodes by `FriendService`, the "declined your request" notice
  stays (dismissed by a withdraw, which syncs) and the 30-day cooldown moved to the GUI, which holds a request back
  until it has passed. `friendRequestCooldown`, `FriendRefusal.COOLDOWN`, the dismissal preference and its self-room
  TODO are gone.
- **M1**: no `UNBLOCK` value; none is unambiguous while its author's block is on. An unknown relation value now
  decodes as a local-only `RelationValue.UNSUPPORTED` and the engine judges its node `UNSUPPORTED`, as for unknown
  room types and event kinds.
- **M2**: not taken; the DM is minted on the first write, as decided.
