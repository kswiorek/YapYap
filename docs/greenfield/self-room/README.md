# Self room

A room of an account with itself, synced between its own devices: notes to self and private settings. First sketched in
[`friends.md`](../../friends/friends.md) §10.

## Why it is greenfield

It would be the first private state an account shares between its devices as history.

## What it attaches to

- `directRoomId(a, a)`, refused today. `TODO: [Self room]` in the code marks this and the other places it plugs in.
- The room fold, for a new event that sets a key to a value.
- Read state, which own devices already exchange outside history
  ([`push-notifications.md`](../../mobile/push-notifications.md) §4) and which stays there.

## First uses

- Notes to self.
- "Close DM": hide a DM from Main without blocking.
- Mutes that apply on every device. They are local to each device now.

## To decide

1. Which settings belong here? Every change is kept forever, so nothing that changes often.
2. What does a device see before it has synced the room?
3. Does it look like a DM, or have its own place in the GUI?
4. A device is removed from the account: what has it kept?
