# Multiple networks

One app in several networks: switch between them, and possibly carry messages across while the other members of each
stay apart. Asked for by the owner on 2026-12-24.

## Why it is greenfield

The app is built around one network: one identity, one chain, one node.

## What it attaches to

- `OrchestratorFactory` takes a data directory and a keyring namespace, so two separate installs can already run side by
  side. The namespace is a development option today.
- The global room has the same fixed id in every network (`RoomId.GLOBAL`), so two networks cannot share a database.
- `YapSession` holds one orchestrator, and notifications, calls and push assume one.
- [Self room](../self-room/README.md), if settings should follow the user across networks.

## Two parts

**Switching** keeps the networks fully separate and is mostly about running and showing several nodes.
**Synchronizing** lets a message cross from one to the other and is the harder part. They can be designed one after
the other.

## To decide

Switching:

1. Do all networks run at once, or only the one on screen? Each has its own Tor service, which costs battery on a phone.
2. How do unread marks, notifications, calls and push wakes show which network they belong to?
3. Is a second account in the same network the same feature?

Synchronizing:

4. What crosses: chosen rooms, chosen messages, or the user's own notes and settings only?
5. Who appears as the author on the other side? Its members don't know the original author and cannot verify them.
6. How do members of a room learn that someone carries it elsewhere, and can they refuse?
7. How much may each side learn about the other's members?
8. How are loops and duplicates avoided when two people connect the same two networks?
