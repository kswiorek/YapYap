# Edit and delete

Change or remove a message after sending it. The menu offers both today and only says "Coming in a later build"
(`MessageActions.kt`); the core has nothing for it.

## Why it is greenfield

History is an append-only log signed by its authors, and every device keeps its own copy. Editing and deleting need a
rule that all of them apply alike, whatever order things arrive in.

## What it attaches to

- Reactions and pins: nodes that point at another message, with one winner per group that every device agrees on
  ([`message-storage.md`](../../message-storage.md) §4). Both are the closest model.
- The render predicate and access bits ([`room events.md`](../../room%20events.md) §12).
- Unknown nodes: an app that predates the feature stores a new node type as `UNSUPPORTED` and builds nothing on it, so
  its descendants wait ([`message-storage.md`](../../message-storage.md) §2). This decides how the feature can roll out.

## To decide

1. Does delete hide a message, or erase its content on every device? The author's signature covers the body, so a device
   that erases it can no longer verify the message or serve it to others. [Message storage](../message-storage/README.md)
   meets the same problem and should reuse the answer.
2. What does a new device, or one that was offline, receive for a deleted message?
3. Who may delete: the author only, or a room's admins too?
4. Is there a time limit? Are earlier versions of an edit visible?
5. Two devices of one account edit at once, or one edits while another deletes: which wins?
6. What happens to attachments, including copies at relays and files already downloaded?
7. What happens to replies, threads, reactions, pins, search and shown notifications that refer to the message?
8. How do older app versions behave in a room where someone edits?
