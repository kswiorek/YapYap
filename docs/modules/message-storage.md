# Message storage: signed bytes, versioned decoders, projections, search

This document is the design of record for how DAG nodes (`DagPayload`: chat text, room events, global events)
are kept on disk, decoded across wire-format changes, projected into columns and searched. It replaces the
pre-fleet rule "no decoders for old layouts" for DAG nodes: signed history is permanent, so every layout shipped
from the first release on stays decodable (pre-release layouts are not: test databases are cleared).

## 1. The rule: bytes are the truth, columns are a cache

A DAG node is authored and signed once. Its bytes never change after that, and every device that holds it keeps,
verifies and forwards **exactly those bytes**:

- A decoded `DagPayload` remembers the bytes it was decoded from. `encode()` returns them unchanged;
  only a node built locally (or changed with `copy`/`withSignature`) is encoded by the current codec.
- The author signature covers a **byte range of the received bytes** (everything before the signature
  field), never a re-encoding. `DagPayload.signedBytes()` returns that range; verification (DAG engine, global
  fold) uses it.
- `messages.message_payload` stores the received bytes. Sync serving and relaying send them unchanged.

Everything else in a `messages` row (and `message_attachments`, `message_fts`) is a **projection**: what the
current code reads out of the bytes. It can be thrown away and rebuilt at any time (§4).

## 2. Wire layout of a DAG node

```
family | formatVersion u8 (= 1) | type | header | bodyVersion u8 | bodyLength u32 | body | signature
```

The body is length-prefixed so a reader that does not know a body version can still find the signature after it.
Any other `formatVersion` fails decode; `bodyLength` is checked against the remaining bytes before anything is
allocated, and the body decoder must consume exactly `bodyLength` bytes.

- **The header is frozen** (`messageId`, `roomId`, `senderAccountId`, `authorDeviceId`, `prevIds`, `createdAt`):
  never changed again. It is everything the DAG, sync and signature verification need.
- **The body is versioned per node type.** Every body decoder ever shipped is kept (`v1` = the first,
  `TEXT`: text, attachments, extension block; events: the event bytes) and converts into the current model. A
  field added later goes into the body's extension block (`WireExtensions`) with no version bump; a version bump
  is only for a layout change.
- New nodes are always written with the newest body version.
- Count prefixes are decode bounds: every id list (`prevIds`, sync ids, frontier tips) is at most `MAX_WIRE_ID_LIST` (256),
  a PING carries at most `MAX_PING_ROOMS` rooms and a room starts with at most `MAX_ROOM_CREATED_MEMBERS` members;
  `ByteReader.readCount` checks a count against its bound and the remaining bytes before allocating. Senders cap their
  own lists at the same bounds.
- No layout older than this one is readable.

### Reaction and pin bodies

`REACTION` (type 5) and `PIN` (type 6) are ordinary DAG nodes with their own body layouts (version 1):

- `REACTION`: target (`MessageId`), key (`u16` string, 1 to 64 UTF-8 bytes, not blank), op (`u8`: ADD = 1,
  REMOVE = 2), extension block.
- `PIN`: target (`MessageId`), op (`u8`), extension block.

The op is explicit, never a toggle. The target is a display hint, like `reply_to`: it is not checked against the room,
may not have arrived yet, and creates no causal hold; the node chains on the room's frontier like any other.

### Bodies this device cannot read

The frame, header and signature of a node are always readable; if the frame itself does not parse, the packet is
refused with `DECODE_FAILED`. Otherwise a body this device cannot read has one of three outcomes:

1. **Content the fold never reads** (`TEXT`, `CALL`, `REACTION`) with an unknown body version is stored as
   `DagPayload.Opaque` with `decode_state = 'UNREADABLE'`, `VERIFIED` and chainable, advertised and served like any
   other node. Only `TEXT` shows in the GUI as a message from a newer version; an unreadable `CALL` renders nothing and
   an unreadable `REACTION` contributes no mark. When an upgrade adds the decoder, reprojection (§4) turns it into a
   real row.
2. **Anything the fold may read** gets the verdict `UNSUPPORTED`: an event node of an unknown kind
   (`GlobalEventPayload.Unknown` / `RoomEventPayload.Unknown`) or body version, read only in its own DAG (`GLOBAL_EVENT`
   in GLOBAL, `ROOM_EVENT` in a room), a `PIN` with an unknown body version (the room fold reads pins), and a node of
   an unknown type byte (`Opaque` with the local-only
   `DagPayloadType.UNSUPPORTED`; the stored bytes keep the real type byte). Its header and signature are still judged:
   a forgery stays `REJECTED` and an unknown author `PENDING`. An `UNSUPPORTED` node is stored, advertised and served,
   never folded, never chainable and never rendered; its descendants stay ancestry-incomplete, like the children of a
   `PENDING` node ([`room events.md`](room%20events.md) §3). Its `decode_state` is `UNREADABLE`, event nodes of an
   unknown kind included.
3. **`REJECTED`** stays for proven forgery and for malformed bytes of a kind and body version this device knows.

An unreadable message's thread placement is unknown: only the frozen header is readable, so its `thread_root`
is null and it shows in the main chat, even if its author posted it inside a thread. It moves into its thread
when an upgrade makes it readable and reprojection (§4) rewrites the row.

## 3. Transient bytes

Outbox, dedup and file-transfer rows hold short-lived envelopes, not history. A breaking wire change may clear
them in its migration; the pull path recovers anything lost. Only signed history needs decoders kept forever.

## 4. Projections and reprojection

Projected columns on `messages`:

| Column                                   | Meaning                                                                                                            |
|------------------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `decode_state`                           | `DECODED` or `UNREADABLE`                                                                                          |
| `projection_version`                     | the projection code version that last wrote this row's projected columns                                           |
| `body_text`                              | the text of a `TEXT` node (null otherwise)                                                                         |
| `reply_to`, `thread_root`, `thread_name` | text extension fields                                                                                              |
| `mark_target`                            | the node a `REACTION` or `PIN` marks (null otherwise)                                                              |
| `mark_key`                               | the reaction key of a `REACTION`; `''` for a `PIN` (null otherwise)                                                |
| `authorization`                          | pins only: `VALID` or `INVALID` as judged by the room fold; null for every other node and for a pin not yet judged |

plus `message_attachments`, `message_fts` (§5) and `message_reactions` (below).

- One function (`MessageProjection`) computes a row's projection from its `DagPayload`. Insert and reprojection
  both use it, so a row is never projected two ways.
- `CURRENT_PROJECTION_VERSION` is bumped whenever the projection changes (a new column, a decoder fix, a new body
  decoder that can read rows previously `UNREADABLE`).
- SQL migrations only change shape: new columns are added nullable / defaulted, with `projection_version` left
  behind. They never try to decode blobs.
- At node start the `MessageReprojector` (orchestrator, started by the node graph before the router) re-decodes every row with
  `projection_version < CURRENT_PROJECTION_VERSION` in batches, one transaction per batch, and rewrites its
  projected columns (including `payload_type`, so a node stored as `UNSUPPORTED` gets its real type once readable),
  attachments and search rows. It does not judge verdicts: re-judging `UNSUPPORTED` room rows after an upgrade is the
  DAG engine's boot sweep (`reverifyAllUnsupported()`, run by the room projector's boot before its re-fold); the global
  fold re-reads
  every node on each fold. It runs in the background; rows it has not reached yet keep
  their old projection. A row whose bytes do not decode is logged and left alone (store-don't-drop); the scan pages
  by `message_id`, so it moves past such a row instead of looping on it. Rows ingested after start are written at
  the current version, so the scan never races ingest. A run that rewrote any row ends by rebuilding
  `message_reactions` from scratch (§4 reactions and pins).

### Reactions and pins

The mark columns above are projection version 3 (`CURRENT_PROJECTION_VERSION`). `mark_target` and `mark_key` make
each mark group plain SQL: a reaction group is every `REACTION` by one author on one target, in one room, with one key;
a pin group is every `PIN` on one target in one room, whoever wrote it (pins always use the key `''`), so any admin's
unpin can end any admin's pin.

`message_reactions` holds one winner per reaction group (room, target, key, author) and per pin group (room, target),
the pin row naming the winning node's author. The winner is the group's maximal
nodes by ancestry (no other group member is its descendant), the highest message id breaking ties; an op of `ADD`
means the author currently has that key on the target, or the target is pinned. Nodes that are `REJECTED` or
`UNSUPPORTED`, or whose
`authorization` is `INVALID`, are not in the group. The whole group is re-read on every recompute, because an
incremental compare at insert can take an orphan for a concurrent node. The message repository recomputes a group in the
same transaction as each write that can change it:

- insert, after the node's `message_parents` edges are written in that transaction;
- a verification-state change, and an ancestry completion;
- an authorization change (the room fold's pin verdicts, [`room events.md`](room%20events.md) §4).

The reprojector's rebuild deletes every winner and recomputes all groups. Pins sit in the same table, so a room's
pinned list is the renderable targets of its winning `PIN` `ADD` rows whose `authorization` is `VALID`, read in one
query (`selectPinned`).

Render predicate: marks never render as message rows (every renderable read excludes `REACTION` and `PIN`), and a node
the room fold judged `INVALID` never renders (`authorization IS NULL OR 'VALID'`). Beyond that, visibility is per access
bit and enforced in SQL ([`room events.md`](room%20events.md) §12; docs/modules/spaces/spaces.md §C.2):

- Each row requires one bit of its author, picked by payload type: `TEXT` needs `WRITE` (bit index 1), `CALL` needs
  `READ`
  (0), `REACTION` needs `REACT` (2); a `PIN` row is judged by the fold's `authorization` and needs `READ`.
- The row renders iff the author's `ACTIVE` `room_members` row holds that bit (`access_bits & (1 << bit) != 0`), **or**
  the row is in the ancestor closure of the author's boundary for that bit. The boundaries are the `removal_node_id` of
  every non-`ACTIVE` row for `READ` (a `REMOVED` or `BANNED` row, or a former member invited again) and the
  `room_access_boundaries` rows for the other bits, matched by bit index. Never held means no boundary, so hidden.
- One recursive CTE over `message_parents`, seeded from both boundary sources and keyed by (account, bit), is repeated
  in the eight renderable reads (the window pages in both directions, the call list, the thread pages and
  summaries, `selectRenderableAmong`, search) and in the two mark reads; each carries a `KEEP IN SYNC` comment, since
  SQLDelight has no query fragments. A change of access or settings re-runs the open windows' mark reads (the room
  fold's
  `AccessChanged` signal).
- Orphans from authors who lost the bit never render: the closure is rooted at a chainable boundary node, so only
  ancestry-complete history is reachable from it. Orphans from authors who hold the bit still render.

The mark reads (the marks of a page's targets and the pinned list) apply the same predicate to the winning node, and to
the target, as the page read does.

## 5. Search

`message_fts` is an FTS5 table holding its own copy of the searchable text (not external-content: `messages` has a
TEXT primary key, so its implicit rowid may change on `VACUUM`):

```sql
CREATE VIRTUAL TABLE message_fts USING fts5(
    message_id UNINDEXED, body, thread_name, file_names,
    tokenize = 'unicode61 remove_diacritics 2', prefix = '2 3'
);
```

- Written only by the projection, in the same transaction as the row's other projected columns.
- `unicode61 remove_diacritics 2` drops accents (`ż`, `ó`, `ć`) and the prefix indexes make `term*` cheap (FTS5
  has no Polish stemmer; prefix queries stand in). It does not fold stroked letters such as `ł` (not an accented
  `l`), so the projection stores, and the query matches, text folded by `MessageSearchQuery.fold` (lowercase,
  `ł ø đ ħ ŧ` to their base letters): that is how `zolw` finds `żółw`. The folded copy lives only in
  `message_fts`; the displayed text is never touched.
- User input is never passed to `MATCH` as FTS syntax: it is folded and split into terms at everything that is not a letter, digit or combining mark, each quoted and
  given a trailing `*`, joined with AND.
- Results pass the same render-visibility predicate as the room pages (per access bit: an author who lost a bit only
  inside that bit's boundary closure, rejected rows never; never-holders never), per room, so hidden rows never leave
  the database. Rooms whose
  genesis has not folded (`UNKNOWN`) are left out, as in the room list. Order: newest first, paged with the
  same `(created_at, message_id)` keyset cursor as the room pages, so a page never shifts as new messages arrive.
- Only readable `TEXT` nodes have a row; events and unreadable nodes are not indexed. A new message is inserted
  without a delete (it has no row yet); reprojection deletes a whole batch's rows in one statement, because
  `message_id` is `UNINDEXED` and a delete scans the table.
- Input bounds: `limit` must be in `1..200` (SQLite reads a negative `LIMIT` as unbounded) and only the first 16
  terms of a query count, so one search cannot return or match without bound.
- Cost: the boundary walk of the visibility rule covers only the boundaries of rooms that hold a match, not every
  boundary of every room.
- Every platform's SQLite driver must provide FTS5 (desktop SQLCipher does; the Android and iOS drivers must be
  built with it) or the schema fails at open.
- The index lives inside the SQLCipher database: plaintext exists only encrypted at rest.
- Each result page carries the query's `SearchTerms`: the GUI finds the match ranges in the text it actually
  shows (rendered markdown, file names) with `SearchTerms.find`, which applies the same rule as the index
  (word prefix, case, `ł`-style folding, and the accented Latin letters `remove_diacritics 2` unaccents). The
  core decides what matches; how a match looks is the GUI's.
