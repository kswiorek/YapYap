## Persistence

SQLDelight/SQLCipher conventions for the encrypted database. This file derives from docs/guide.md §2 (persistence
service) and §4 (schema rules — the authoritative rules-of-the-code document), with event-log FK policy from docs/modules/global
events.md.

### Schema changes ship with a migration; FKs off + foreign_key_check

Every schema change ships with a migration — the database is the only thing that has to survive a rewrite. Migrations
run with foreign keys off and are checked with `foreign_key_check` before they come back on, so a table can be rebuilt
in place (SQLite's procedure for changes `ALTER TABLE` can't make). The one exception is a structural change existing
stores cannot migrate from — it must say so in the same change, and those stores are then cleared by hand.

Source: guide.md §4.

### persistence is infrastructure, not a layer; stores live with their owner

The persistence package holds only the database itself: SQLDelight schema (`.sq`), migrations (`.sqm`), driver and
column adapters, and the generated queries. It is infrastructure, not a layer. Stores — interface and SQL
implementation — live with the layer that owns their tables: `crypto/store`, `routing/store`, `orchestrator/store`,
`orchestrator/identity`.

Source: guide.md §2.

### The log is the source of truth; no FKs from messages to identity tables

The `messages` FKs to `accounts`/`devices` were removed: the event log is the source of truth, the tables are derived,
and authorship validity is position-dependent — a static row-existence FK was semantically wrong. `room_id` and
`causal_hold` FKs stay. Bootstrap-targeting tables deliberately carry no FK to devices (the user-supplied endpoint
override is preferred over the DB lookup at dispatch).

Source: global events.md §6, §8.2.

### Stores hand out composed views of their child tables; consumers never assemble them

When a consumer needs a parent row composed with its child table (the candidate-asking loop needs a pull-attempt row
plus its declined devices), the store that owns those tables exposes it as a named view, written once in the store's
file: `FilePullAttemptStore.candidateLedger(pullClass): CandidateLedger<FileId>`, `SyncAttemptStore`'s
`candidateLedger(): CandidateLedger<SyncId>`. No consumer-side adapter wrappers ("docks") — we control all the
interfaces, so there is no need for wrappers. The read is one statement (a LEFT JOIN, the page limit applied to parents
in a subquery), never one query per row. This is intra-layer; "the reading layer declares the view" applies only to
cross-layer reads (`DeviceDirectory`, `PeerKeyDirectory`).

Source: docs/history/file/cleanup.md §2.7, §7.
