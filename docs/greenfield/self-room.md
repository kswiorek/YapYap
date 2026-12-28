# The self room: notes to self, private settings and archived rooms

**Status: approved 2026-12-28, being built on `next-version`.** Issues
[#32](https://github.com/kswiorek/YapYap/issues/32) (the self room) and
[#66](https://github.com/kswiorek/YapYap/issues/66) (archiving rooms), built together.

An account gets a room with itself, synced between its own devices. It holds **notes to self** (messages and files) and
the account's **private settings**: which rooms are archived, muted and pinned, the order of the spaces, and what
concerns friend requests. It replaces the sketch in [`friends.md`](../modules/friends/friends.md) §10.

## 1. What the user gets

- **Notes to self**, a room that is always in the room list, for text and files, like any other chat.
- **Archive** for any standalone room or DM. It leaves the list and goes silent, and can be opened, searched and
  unarchived at any time. Leaving a room offers to archive it.
- **Pin, Mute and Archive** in a menu on the rooms of the normal list. Today only space rooms have a menu, and nothing in
  the app can pin a room.
- These settings, and the order of the space rail, are the same on every device of the account.

Not part of this: saved messages and private nicknames ([#69](https://github.com/kswiorek/YapYap/issues/69)), a personal
sticker collection ([#33](https://github.com/kswiorek/YapYap/issues/33)), a status the user sets
([#65](https://github.com/kswiorek/YapYap/issues/65)).

## 2. The room

- **Id.** `selfRoomId(a) = uuidFromHash(SHA-256("YapYapSelfRoomV1" || a))`. Every device of the account knows it without an
  exchange, as with a DM.
- **Type.** `RoomType.SELF`. Its value is local only (negative, like `UNKNOWN`): the genesis below implies it, and
  `RoomCreated` refuses it.
- **Genesis.** A room event of its own, `SelfRoomCreated`, with no fields. The first write creates it. Two devices that
  write first at the same time create two roots of one DAG, merged by the next write, as in a DM.
- **Members.** Only the account, with every access bit. The fold ignores every membership, admin and room setting event.
- **Who may write.** A node by any other account in a known account's self room is `REJECTED`, judged from the id, like an
  outsider's node in a DM. So is a `SelfRoomCreated` whose room id is not its author's.

Everything else is the existing room machinery: end-to-end encryption, relay copies, pings and sync between the account's
devices, search, reactions, pins, threads and files.

**Why its own genesis event.** An older version judges a `RoomCreated` with one member or an unknown room type as
`REJECTED`, which is final: the self room would stay broken on that device even after its update. An event of an unknown
kind is kept as `UNSUPPORTED` and judged again after the update.

**What it does not do.** No calls, no typing, and it cannot be left. The account's own messages never count as unread and
never wake its phones, so a note arrives silently, with the next sync.

## 3. The settings event

`AccountSettingsSet(entries, initial)`, a new room event, valid only in a self room. Each entry is a key and a value;
no value removes the key.

| Key                             | Value                                                         |
|---------------------------------|---------------------------------------------------------------|
| `room.hidden.<room id>`         | present: archived, or for a space room hidden                 |
| `room.muted.<room id>`          | present: muted                                                |
| `room.pinned.<room id>`         | present: pinned to the top of the list                        |
| `rail`                          | the spaces in order, with their folders (name, colour, spaces) |
| `friends.cooldown`              | days a further request of a declined account is held back     |
| `friends.seen.<account id>`     | when the newest request shown to the user was sent            |

- **The last write wins**, per key, in canonical order. All devices end with the same settings.
- **An unknown key** is stored and has no effect. After an update that knows it, the fold at start reads it.
- **Bounds.** The number of entries and the sizes of a key and a value are protocol constants checked at decode. A key needs room for an account id
  (64 characters) after its prefix. A writer
  with more than fits one message splits it.
- **Every write is kept forever**, so only what changes rarely belongs here. A write that changes nothing is not sent, a
  dragged space is written once it is dropped, and seen requests are written together. Whether a rail folder is open stays
  on the device. Drafts and read positions stay out.

**Why not `SettingSet`.** Its values are limited to 64 bytes, too few for the rail. Raising the limit would make older
versions reject the event for good.

### 3.1 Taking over the settings of today

These settings are in each device's preferences now, so devices disagree. After the update every device publishes its own
once, with `initial` set.

- **An initial entry counts only if nothing wrote its key before it** in canonical order, and any normal write replaces it.
- So archived, muted and pinned rooms of all devices add up, and for the rail the first device in canonical order wins.
- A device that updates weeks later cannot bring back what the user has changed since.
- The old preferences are cleared once the event is stored. After a crash in between it is published again, which changes
  nothing.

## 4. In the core

- **Fold.** `RoomFold` gets a branch for the self room next to the one for DMs. Its output carries the settings.
- **Table.** `account_settings (key, value)`, owned by the orchestrator and written only by the fold's commit, with a
  migration.
- **`AccountSettingsService`**, new on `OrchestratorRuntime`:
    - `settings: StateFlow<AccountSettings?>`: typed (room ids, instants, a rail type), null until read from the table.
      Notifications wait for it, so that a muted room does not alert at start.
    - one suspend function per setting, and one that takes over the old preferences. They return an `Outcome`; a
      device that is not confirmed yet, or still syncing the room, gets `NotReady`.
- **`RoomService`.** The self room is always in `rooms`, also before anything is stored of it, once the device is confirmed.
  `leaveRoom` and the member functions refuse it with a value of its own.
- **First write.** `ensureDirectRoom`, which creates a DM on its first write, does the same for the self room.

The core stores these settings and syncs them; it does not act on them. What a muted or archived room means stays with the
GUI ([`gui-boundary`](../../.maister/docs/standards/frontend/gui-boundary.md)).

## 5. Archiving

One flag with two names. A space room can already be hidden; archiving a standalone room is the same flag. In the code it
stays `hidden`, because `archived` already means "read-only for everyone", which an admin sets on a space or its rooms. In
the app it is **Archive** for standalone rooms and DMs, and **Hide** for space rooms, as now.

### 5.1 Leaving and archiving

| The user picks                         | What happens                                                                          |
|----------------------------------------|---------------------------------------------------------------------------------------|
| Archive, a group they are a member of  | A dialog with "Also leave the room", off. For the owner it then asks for a successor. |
| Archive, a DM or a room already left   | Archived at once                                                                      |
| Leave                                  | The dialog of today with "Also archive", on                                           |
| Unarchive                              | At once. It does not rejoin the room.                                                 |

- Leaving comes first. If it is refused, the room is not archived.
- The last member of a room owns it and cannot leave, since there is no successor. It can archive the room.
- **Being removed or banned archives nothing.** The room stays in the list and readable until the user archives it.

### 5.2 An archived room

- It is listed only behind the **Archived** entry of the room list, next to "Message requests" and "Blocked". The entry shows
  while there are archived rooms, with the number of them that have unread messages, muted ones left out.
- **It stays archived and silent**: new messages, mentions and being added again do not bring it back or notify, and its
  calls do not ring. The call can still be joined inside the room.
- Opening it, writing in it or searching it does not unarchive it. The room menu does.
- A room in message requests can be archived too, and still loads media only on a click. A blocked room stays under
  Blocked and is not offered Archive.

Two changes to code that exists: `ringableRooms` also leaves out hidden rooms, which includes a hidden space's rooms, and
`listedIn` leaves them out of the main list and message requests.

## 6. The rest of the GUI

- **Notes to self** shows the account's own picture and a fixed title. It sorts by its last message like every room, so it
  starts at the bottom, and can be pinned. It cannot be archived or muted. The New message dialog and the own profile open
  it as well.
- **Its chat** has no call buttons, no member panel and no Leave.
- **The room menu** opens on a right click or a long press: Pin, Mute, Archive, and Leave where it applies.
- **The friend request cooldown** gets a field in the settings.
- **Muting is for the whole account.** What differs per device is do not disturb
  ([#24](https://github.com/kswiorek/YapYap/issues/24)).

## 7. Accepted limits

- A device added after the account left a room never receives that room, so it is missing from its archive. Noted in
  [#31](https://github.com/kswiorek/YapYap/issues/31).
- The rooms of a space one left or was removed from still disappear. Also noted there.
- A device on an older version neither shows the self room nor follows its settings until it updates.
- Two devices that change the rail while apart: one order wins, they are not merged.

## 8. Decisions

| #  | Decision                                                                                         | By     |
|----|--------------------------------------------------------------------------------------------------|--------|
| 1  | Archiving is separate from leaving, only for the own account, and can be undone                  | Owner  |
| 2  | A room one was removed or banned from stays readable                                             | Owner  |
| 3  | An archived room stays silent for messages and calls, and after being added again                | Owner  |
| 4  | The self room is a normal room the user can write in, and is always in the list                  | Owner  |
| 5  | Self room, archive and the other settings are built together, with no version that only archives locally | Owner |
| 6  | Mutes, pins, the rail and the friend request settings are part of it                             | Owner  |
| 7  | The self room and its settings have events of their own, for older versions' sake                | Agreed |
| 8  | Devices take over their old settings through `initial` entries                                   | Agreed |
| 9  | Pin, Mute and Archive get a menu in the room list, and the cooldown a field                      | Agreed |
| 10 | Notes to self cannot be archived, and starts at the bottom of the list                           | Agreed |
| 11 | Mutes have no exception per device                                                               | Agreed |

Rejected:

- **Archiving stored on each device first**, synced later: a step to be replaced soon after.
- **A payload between own devices like the read state**, instead of a room: it needs its own rules for order and for new
  devices, which a room already has, and notes need the room anyway.
- **A DM with oneself** (`directRoomId(a, a)`, the sketch of `friends.md`): a pair is two accounts everywhere in that code, and
  older versions would reject it for good.
- **Bringing an archived room back on a new message**, as Discord does with a closed DM.

## 9. Steps

1. **Room:** id, type, `SelfRoomCreated`, verdicts, fold, first write, `RoomService`.
2. **Settings:** `AccountSettingsSet`, fold, table and migration, `AccountSettingsService`.
3. **Taking over:** the GUI reads mute, hide, pin, rail and friend request settings from the service, and publishes the old
   ones once.
4. **Room list:** Notes to self, the room menu, the Archived view, the two dialogs, the cooldown field.
5. **Docs:** this file moves to `modules/`; `friends.md` §10, `room events.md`, `gui-api.md`, `guide.md` and the GUI docs follow.

**Tests**

- Codec round trips and decode bounds of both events. The bytes of both decode as `Unknown` when the kind is not known.
- Verdicts: a wrong room id, another account's node, `RoomCreated` with `SELF`, each rejected.
- Fold: two roots; last write wins in either order; an initial entry before, after and concurrent with a normal one; two
  initial ones; unknown keys; ignored membership events. A fuzzer, paired with those of the other folds.
- Service: a write that changes nothing sends nothing; refusals; the takeover run twice.
- GUI: which list a room is in for every mix of hidden, blocked, request and left; notifications, ringing and badges of an
  archived room; leaving refused does not archive.
- In the podman sandbox: two devices of one account, one offline while the other archives; a third added later gets notes and
  settings.

**Done when** both devices of an account show the same notes, archive, mutes, pins and space order, also after one was offline
and after an update from the current version.
