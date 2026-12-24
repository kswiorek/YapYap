# Custom emoji and stickers

Pictures a space adds for its members to use in messages and reactions. One design for both.

## Why it is greenfield

Every device must show the same picture for the same code, also when it was changed or removed later.

## What it attaches to

- Reaction keys, which are free text of up to 64 bytes ([`message-storage.md`](../../message-storage.md) §2).
- Space pictures, already spread to every member ([`spaces.md`](../../spaces/spaces.md)).
- The `:shortcode:` completion and the emoji picker, which has room for another tab.

## To decide

1. Who may add and remove them, and does that need a new access bit?
2. How many, and how large? Every member stores all of them.
3. Can a space's emoji be used outside it, where others may not have the picture?
4. What do old messages show once an emoji is removed?
5. What does an older app version show?
6. Is a sticker a message of its own kind, or an attachment?
