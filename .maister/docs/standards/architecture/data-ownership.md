## Data Ownership

Who writes which table. This file derives from docs/guide.md §4 (the ownership table and rules — the authoritative
rules-of-the-code document), corroborated by docs/modules/global events.md and docs/modules/room events.md; per-table ownership is
enforced by `ArchitectureTest`'s `queryOwners` map.

### Every table has exactly one owning layer

Every database table has exactly one owning layer and only that layer writes it. Other layers read through narrow
read-only interfaces that the *reading* layer declares (the router's `DeviceDirectory`, crypto's `PeerKeyDirectory`). A
store with write methods is handed only to the component allowed to write. The full ownership table in guide.md §4 is
normative; adding a table means adding a row there and an owner in the same change.

Source: guide.md §4, §9.

### Folds are the only writers of chain-derived state; services publish events

State derived from the event chains is written only by the folds. Services acting on the user's behalf (add a member,
remove a device) must publish an event and let the fold write the projected tables; they never write the projected
tables directly. If identity or room state must change, publish an event.

Source: guide.md §4.

### Router reachability data never enters the identity model

What the router learns about reaching a device (proven endpoint, availability, last seen) is router state in routing's
own tables (`device_routes`), never part of the orchestrator's identity model, and never shown as a person's presence: what
an account shows is what its devices say (`Presence.accountStatuses`, docs/modules/shown-status.md), reported per account,
never per device. The endpoint a device declared on the chain is identity
data and stays with the orchestrator; a proven endpoint overrides the declared one in routing's `device_routes`.

Source: guide.md §4.

### Full IdentityStore held only by the composition root

The full identity store (`IdentityStore`) is held only by the composition root. Every other component receives only the
narrow view it needs: `IdentityReader`, `IdentityWriter`, `ProvisionalIdentitySeeder`, `LocalIdentityStore`,
`PeerKeyDirectory`, `DeviceDirectory`.

Source: guide.md §4.

### Generated SQLDelight queries stay in their owner's package

Each `.sq` file's generated `*Queries` class is used only in the package that owns those tables; `ArchitectureTest`
checks this via its `queryOwners` map (e.g. identityQueries → orchestrator.identity, roomQueries → orchestrator,
messageQueries/syncQueries → orchestrator.store, cryptoQueries → crypto.store, outbox/dedup/routesQueries →
routing.store, fileQueries → orchestrator.file).

Source: guide.md §4.
