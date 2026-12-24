# Message storage

Let a device drop old messages, and forget a space it has left. Messages are kept forever today. Deleting a file frees
its bytes, but nothing removes messages.

## Why it is greenfield

Every device can serve history to every other, and sync assumes that who advertises a room's tips can hand over what is
behind them. A device that dropped part of it breaks that assumption.

## What it attaches to

- Sync and the serve gate ([`guide.md`](../../guide.md) §6).
- The room and global folds, which read events from the whole history, so membership events cannot simply go.
- [`spaces.md`](../../spaces/spaces.md), which leaves "forget this space" for later.

## To decide

1. What may go: message content only, or whole nodes?
2. How does a device say "I had this and dropped it", so that others ask someone else?
3. Must someone keep everything? If all devices prune, the history is gone.
4. Is it by age, by size or by hand, and per room or for the device?
5. Does a device that forgot a space fetch it again when it rejoins?

Waits for [edit and delete](../edit-delete/README.md), whose first question is the same one.
