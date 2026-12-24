# Parked

Not planned, with the reason, so that nobody has to work it out again. Taking one up is the owner's decision.

| Idea | Why it waits |
|---|---|
| **Group keys** for messages | Would save uploads and relay copies in large rooms. Encryption is the fastest part of sending, text is small at 20–40 people, and a ban would then need new keys for everyone left; today a banned device holds nothing shared ([`e2ee.md`](../modules/e2ee.md), Bans and keys). It would also rebuild the send path and move work to relays. If small files to large rooms get slow, sharing the key for files alone is possible ([`file/design.md`](../modules/file/design.md) §1). |
| **GIF search** | Needs an outside service, which would see every search. Sending GIF files works. |
| **Showing others that you are idle** | Small to build, but a privacy choice. |
| **Stage, forum and announcement channels, server events, a welcome screen** | Copied from Discord's list; nobody has asked for them. |
| **SFU for calls** | Calls are a full mesh, which suits small groups ([`av/design.md`](../modules/av/design.md)). |
| **Watchdog and a clearnet fallback** | Sprint 7 ideas from the [early plan](../history/early-planning/sprints.mmd). |
