## Commit Messages

A commit's subject is published: a release's text on GitHub lists the newest ten since the release before it
(`tools/release/notes.sh`). Write it for someone who uses YapYap.

### The subject says what changed for the user

One line, `<area>: <what is different now>`, in lower case without a full stop. The area is the part of the app or the
system: `presence`, `push`, `router`, `desktop notifications`, `home assistant`. Name the effect, not the code that was
edited; the reasons and the details go in the body, which no release shows.

- Good: `presence: relays don't make their owner look online, silent peers go offline on time`
- Good: `router: don't lose messages when the app closes soon after sending`
- Bad: `fixes`, `update banner fixes`, `PresenceService: filter getDeviceRole`

### Work no user notices gets a prefix that leaves it out

The release text skips merge commits and every subject that starts with one of these, with or without a scope
(`docs(push):`):

| Prefix | For |
|---|---|
| `docs:` | documentation and standards |
| `test:`, `tests:` | tests only |
| `testnet:` | the test network |
| `ci:` | workflows, release scripts |
| `pages:` | the Pages site and the package repositories |

Use them only when nothing changes in the app or the relay: a fix with its tests and docs takes the fix's area. A
change of both kinds is better as two commits. A new prefix to leave out goes into `notes.sh` and this table together.

Sources: owner decision (2026-12-25) · tools/release/notes.sh · README.md (Releasing).
