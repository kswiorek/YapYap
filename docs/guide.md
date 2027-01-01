# YapYap Backend Guide

This guide explains what YapYap is, how the core is layered, and the rules new code must follow. It describes
the design, not the current state of any one class: when the code and this guide disagree, treat that as a bug
in one of them and raise it, don't silently follow the code.

All docs, and where unfinished work is listed: [`README.md`](README.md). Deeper references: [`transport.md`](modules/transport.md) (Tor/WebRTC links), [`router.md`](modules/router.md) (router
internals), [`e2ee.md`](modules/e2ee.md) (sessions and ratchets), [`envelope-redesign.md`](modules/envelope-redesign.md)
(the one envelope every family shares, and the small-file path on seals and hops), [`file/design.md`](modules/file/design.md)
(file transfer design), [`webrtc-health.md`](modules/webrtc-health.md) (WebRTC session repair and reachability),
[`global events.md`](modules/global%20events.md)
(accounts,
devices, admin chain), [`room events.md`](modules/room%20events.md) (rooms and membership), [
`friends/friends.md`](modules/friends/friends.md)
(friends, DMs and room placement), [`gui-api.md`](modules/gui-api.md) (what the GUI may use), [`updates.md`](modules/updates.md)
(network settings from a policy file, release updates).


## 1. What YapYap is

- A messenger for a small trusted network (about 20–40 people). Correctness, resilience and maintainability win
  over scale.
- No servers it depends on. Every device runs the Kotlin core as a library; the same core runs headless on
  optional always-on nodes (e.g. a Raspberry Pi) that act as relays and availability anchors.
- Traffic:
    - text and small images over Tor, with store-and-forward through relays when the recipient is offline;
    - a direct low-latency path over WebRTC when both sides are online;
    - large files and audio/video over WebRTC peer-to-peer, signaled over Tor (over the session itself once it
      is up).
- The GUI is Compose Multiplatform. The frontend is ordinary messenger UI; the backend is where the novel work
  is, and it is what this guide is about.

## 2. The layer model

The core is layered like a small network stack, not like a three-tier app. Three layers carry traffic, top to
bottom, and a few services sit beside them.

```
  GUI ──► Orchestrator   accounts, rooms, messages, history (DAG), folds, onboarding, sync
              │  AccountId + payloads
              ▼
          Router         devices, envelopes, outbox, ACK/NACK, dedup, links, relays, pings
              │  PeerId / TorEndpoint + BinaryEnvelope
              ▼
          Transports     Tor streams, WebRTC data channels: bytes in, bytes out

  Beside them:  protocol (wire types + codecs) · crypto (keys, E2EE) · protection (envelope sign/encrypt)
                storage (SQLDelight, keyring) · config · logging
  Built by:     the composition root (wiring)
```

The GUI (`:composeApp`) is one front end; the headless relay (`:headless`, docs/modules/headless/plan.md) is the other: a
small CLI that runs the same core in `HEADLESS_RELAY` mode and reaches it only through the same public entry types
(`OrchestratorFactory`, `Orchestrator`).

A three-layer split (presentation / business / data) would merge the router and the transports into "data" and
lose the boundary that matters most here: who knows about devices and packets, and who doesn't.

### Orchestrator — "what is said, and to whom"

- Speaks **accounts, rooms and payloads**: `AccountId`, `RoomId`, `MessagePayload`, `BootstrapPayload`, global
  and room events.
- Owns the message history (the DAG), the global and room folds, onboarding and recovery, typing and call presence
  state, and **sync**
  (working out what is missing, serving sync requests, retrying them).
- Hands a payload to the router addressed to an account and gets back an account-level report. Its own onion
  endpoint (for invites and its own AddDevice) comes from `Router.localTorEndpoint()`; what the roster shows an account as
  comes from `Presence.accountStatuses`, per account and for display only. Other devices' endpoints in the roster are
  the ones they declared on the chain.
- Models devices only as **members of an account**: an `Account` carries its `AccountDevice`s, which hold
  identity facts (keys, type, status, provisional, declared endpoint) and nothing the router learned about reaching
  them. It may name a device as the
  *subject* of an identity fact (add/remove a device, re-verify messages from a device) using `PeerId`, but **never
  addresses** one. The single exception is bootstrap: before an account exists, an
  intro or recovery request is sent to a device id plus an out-of-band `TorEndpoint`.
- Fans out per room; the router fans out per account. Whoever authors a room or global event reads the room's
  members after the fold commits, so a just-added member is included and a removed one is not.
- Hosts services for the network (`orchestrator/hosting`): a TURN server, a push gateway. They live in `services.toml` in
  the data directory, a file its owner may edit. `HostedServicesStore` is the one place that reads it; the app's form
  (`runtime.hosting`) and Home Assistant's start script only write it. `DeviceServicesPublisher`, the only publisher of
  the device's `SetDeviceServices` list, publishes what the file says, and nothing while it can't be read
  ([`headless/plan.md`](modules/headless/plan.md) §9.2). `runtime.push` exposes the gateways and this device's push target
  ([`mobile/push-notifications.md`](modules/mobile/push-notifications.md) §2).
- Hands messages over to the account's own phones when a desktop's user is away (`orchestrator/push/PhoneHandover`, §5.3
  there). It names messages only; which devices are phones and how they are woken is the router's (`OwnDevices`).
- Says what the user is shown to others as, from how the device is used, calls and the status they chose
  (`orchestrator/status/OwnStatus`, [`shown-status.md`](modules/shown-status.md)).
- Keeps what the account has read (`orchestrator/read`, §4 there) and exchanges it with the account's other devices, so
  that a phone woken for a message read elsewhere stays quiet.
- Never sees `BinaryEnvelope`, packet ids, link or session state, transport types, or Tor types.

### Router — "get this payload there"

- Speaks **devices and envelopes**: `PeerId`, `BinaryEnvelope`, packet ids.
- `Router` is only a lifecycle plus one service per concern: `messages` (`MessageCarrier`, both push and pull),
  `bootstrap` (`BootstrapCarrier`), `presence` (`Presence`), `files` (`FileCarrier`) and `calls` (`CallCarrier`:
  call presence, handed up per sending device under an opaque handle, never a `PeerId` to address; and which
  local media sources go to which handles, kept applied on the WebRTC sessions), plus `push`
  (`Push`: waking the account's own phones, `unwakeableAccounts`, whose phones no linked push gateway can wake, and what
  this device's own gateway forwarded) and `ownDevices` (`OwnDevices`: whether the user is active on another desktop of
  the account, and the calls declined there).
  An orchestrator component takes the services it uses, never the whole router.
- Fans a payload out to every device of the target account, protects it (via protection), queues it in the
  outbox, picks a link, retries, deposits relay copies, and handles ACK/NACK and dedup.
- Keeps links alive, sends pings, and tracks peer availability, which stays its own. What accounts are shown as is
  another thing, said by their devices ([`shown-status.md`](modules/shown-status.md)): it exposes that **per account
  only** (`accountStatuses`, which leaves relays out); which device carries an account stays inside the router.
- Reads accounts and devices through `DeviceDirectory` (account → devices, status, the endpoint a device
  declared), a read-only view it declares, and who it is through crypto's `LocalIdentity`. What it learns about
  reaching peers (proven endpoints, reliability, last seen) is its own state, in its own table (§4).
- Treats payloads as opaque beyond their routing header. Orchestrator values such as a `RoomId` may pass through
  it (a typing indicator's room, the frontiers in a ping): it **carries them, never interprets them**. It never
  branches on a room, never looks at the DAG or membership, and never decides what content to send. When it needs
  content it does not own (the frontiers it
  advertises in a ping), it asks through an interface it declares itself, implemented by the orchestrator.
- Folds transport health into its own vocabulary: Tor's into `LocalTransportStatus` (`Presence.localTransportStatus`),
  the
  WebRTC reachability probe into `DirectLinkStatus` (`Presence.directLinkStatus`); both are public types the
  orchestrator and the GUI use as they are, and transport types stop at the router.
- Wakes an offline device by push when the orchestrator asks (`wakePhones` on `sendMessage`, `ringingFor` on `sendPresence`;
  the orchestrator decides which content is worth a wake). `PushWakes` files what is owed, and the candidate loop that
  syncs and files use asks one push gateway after the other until the phone links. As a push gateway it forwards a wake
  only between active devices, never as an open relay (`routing/push`;
  [`mobile/push-notifications.md`](modules/mobile/push-notifications.md) §1).
- Beside the outbox it owns a direct channel path: large files are pulled over per-fetch WebRTC data channels (fetch
  frames straight between the transport channel and the file code, no envelopes, no outbox rows, no
  routing rows — files now, AV later). The same per-account vocabulary applies; devices and channels stay inside.

### Transports — "move these bytes"

- Speak **remotes and bytes**: a session key (`PeerId` for WebRTC, `TorEndpoint` for Tor) and `BinaryEnvelope`
  frames.
- Implement `SessionTransport<K>`: per-remote session states, idempotent open/close, send on an open session.
- Know nothing about the database, accounts, identity, crypto sessions or retry policy. The only key a transport
  holds is its own (the onion key, kept in Tor's state directory).
- The push senders (`transport/push`: FCM HTTP v1 and WebPush over Ktor's HTTP client) are not session transports.
  Each call posts one wake to a push service, with the target and the gateway's credentials the caller hands in; the
  FCM sender keeps only its OAuth2 access token, in memory. Google's JSON is read with kotlinx.serialization there
  and nowhere on YapYap's wire. A WebPush endpoint is another member's input, so that sender follows no redirect and
  connects only to public addresses ([`mobile/push-notifications.md`](modules/mobile/push-notifications.md) §2.2).
- Details: [`transport.md`](modules/transport.md).

### Services beside the layers

- **protocol** — wire types and codecs: the one `BinaryEnvelope` every family shares (a signed hop
  header, a public routing header, end-to-end content) and each family's routing header (`MessageHeader`,
  `SignalHeader`, `SystemPayload`, `BootstrapHeader`, `FileHeader`), ids (`AccountId`, `PeerId`, `RoomId`,
  `MessageId`, `SyncId`, `TorEndpoint`, `ContentId`), and the observability profiles (`EnvelopeObservability`) that
  say which routing metadata is visible on the wire. Also the public identity vocabulary that travels on the wire
  (`protocol/identity`:
  public
  keys, prekey ids, `SignedPreKey`, `AccountIdentity`, `DeviceIdentity`) and the WebRTC signal types. It is the
  bottom of the graph: it depends on nothing else in the core. Codecs encode and decode; signing, hashing and
  encryption happen elsewhere (e.g. room ids are hashed by the DAG's `RoomIds` from bytes `protocol` defines).
- **crypto** — primitives (`CryptoProvider`), private keys (`crypto/keys`), identity services, signatures, and 1:1
  E2EE (X3DH, Double Ratchet, session manager). The identity services: `LocalIdentity` (who this device is;
  readable by every layer), `LocalKeys` (this device's private keys; crypto, protection and setup only) and
  `PeerKeys` (peers' public keys, strictly resolved). Owns its stores, including the keyring-backed key store.
- **protection** — the hop layer (`HopProtection`: every envelope is signed by the device that sends it,
  relays included, and verified by the device that receives it) and each family's content protection (encrypt, decrypt;
  file seals and chunk AEAD). Used by the router; built on crypto.
- **persistence** — the database only: SQLDelight schema (`.sq`, `.sqm`), driver and column
  adapters, and the generated queries. It is infrastructure, not a layer. Stores — interface and SQL
  implementation — live with the layer that owns their tables: `crypto/store`, `routing/store`,
  `orchestrator/store`, `orchestrator/identity` (§4). So do the types a column maps to (`OpkStatus` in
  `crypto/store`, `VerificationState` in `orchestrator/dag`); the schema may name them, hand-written
  persistence code does not.
- **config** — each layer defines its own config type next to its code (`OrchestratorConfig`, `RouterConfig`,
  `TorBackendConfig`, …). `config` itself holds only layer-free types: the GUI's setting model (`Setting`,
  `ConfigValue`, `UpdateResult`) and the config-file watcher. The aggregate of all layer configs (`RuntimeConfig`), the
  settings registry that maps file keys onto it, and loading, watching and distributing
  config live in the composition root. So do the defaults the settings apply onto: where a default differs by device
  type, `wiring/runtimeDefaultsFor` picks it, and no layer branches on the platform to choose a config value. The
  network's values come from its policy file over HTTPS through Tor: `wiring/NetworkPolicyLoader` fetches it, and
  `ConfigStore.applyNetwork` takes it whole or not at all and caches it in `state.toml` ([updates.md](modules/updates.md) §2).
- **Size limits** — each layer states only its own framing overhead (`BinaryEnvelope.maxContentBytes`,
  `CryptoLimits.forSessionWireFrameBudget`); the composition root chains them from the transport limits
  (`wiring/MessageLimits`, `wiring/FileLimits`) and hands each consumer its piece: the router
  `TransportLimits` and `FileLimits`, crypto `CryptoLimits`, the orchestrator the max text size and message frame
  budget.
- **logging** — `AppLog` and the `guarded` catch-and-log helper, usable everywhere.
- **media** — the media service ([`av/design.md`](modules/av/design.md) §8.1), between the transport and the orchestrator: the
  platform's native media stack (`MediaNative`:
  the WebRTC engine the transport borrows, and the devices) and the common `Media` the GUI reads
  through `OrchestratorRuntime.media`. It holds every native track, by `LocalSourceId` and `RemoteStreamId`,
  and hands them to the transport through its `MediaTracks` port; the layers pass only the ids. Native objects
  never leave it (and the GUI's renderers, later).

## 3. Dependency rules

A package may import only what its row allows (plus `logging`, `config`, `persistence` and the standard
libraries).

| Package      | May depend on                                                                                    |
|--------------|--------------------------------------------------------------------------------------------------|
| protocol     | —                                                                                                |
| transport    | protocol                                                                                         |
| crypto       | protocol                                                                                         |
| protection   | crypto, protocol                                                                                 |
| routing      | transport, protection, protocol, crypto's identity views (`crypto.identity`)                     |
| orchestrator | routing (`Router`, its vocabulary, and the ports it declares), crypto, protocol, media (its API) |
| media        | transport (the engine and the ports it declares), protocol                                       |
| config       | protocol                                                                                         |
| persistence  | protocol                                                                                         |
| wiring       | everything                                                                                       |
| `:headless`  | the core's public entry types only (`OrchestratorFactory`, `Orchestrator` and their vocabulary)  |

`config` and `persistence` are importable from every layer, so they never import a layer back (only
`protocol` and `logging`); otherwise they would be a back door around the table.

Consequences:

- When a lower layer needs something from a higher one, it **declares an interface in its own package** and the
  higher layer implements it. The composition root connects them. Lower layers never import upper-layer types.
- Exceptions cross a layer boundary only as the receiving layer's own vocabulary (e.g. a crypto failure becomes a
  protection verdict before the router sees it).
- The rules are checked by `ArchitectureTest` (jvmTest); a new dependency that breaks the table fails the build.
  Violations still being worked off are listed there by file as known debt — the list only shrinks.

## 4. Data ownership

Every table has exactly **one owning layer**, and only that layer writes it. Other layers read through narrow
read-only interfaces that the *reading* layer declares (the router's `DeviceDirectory`, crypto's
`PeerKeyDirectory`). A store with write methods is handed only to the component that is allowed to write.

| Tables                                                                                                                      | Owner        | Writers                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
|-----------------------------------------------------------------------------------------------------------------------------|--------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `accounts`, `devices`, `signed_prekeys`, `device_services`                                                                  | orchestrator | the global fold (`IdentityWriter`); intro seeding of provisional rows (`ProvisionalIdentitySeeder`, onboarding only); this device's own rows and prekeys at setup and rotation (`LocalIdentityStore`: provisioning, pending/published/deleted prekeys)                                                                                                                                                                                                                                                                                                                                                                                                 |
| `network_genesis` | orchestrator | the global projector (`NetworkGenesisStore`): the genesis this device holds to, pinned once ([`global events.md`](modules/global%20events.md) §3) |
| `device_push_targets` | orchestrator | the global fold (`IdentityWriter`): each device's push target, from its latest `SetPushTarget` ([`mobile/push-notifications.md`](modules/mobile/push-notifications.md)) |
| `crypto_sessions`, `crypto_session_skipped_keys`, `crypto_session_generations`, `one_time_prekeys`, `peer_one_time_prekeys` | crypto       | the session manager (`crypto_session_generations`: the high-water mark its next initiator generation must be above), the one-time prekey stores and crypto maintenance (which also forgets banned peers)                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| `messages`, `message_parents`, `causal_hold`, `message_attachments`, `message_fts`                                          | orchestrator | the DAG engine (`message_fts`: the full-text search index, written only with the projection; `message_attachments`: the file serve gate's index plus the attachment's file name, MIME type and total bytes, per [`file/design.md`](modules/file/design.md) §9); the room fold writes `messages.authorization` (pins only); the message reprojector rewrites the projected columns of `messages` and the `message_attachments` and `message_fts` rows ([`message-storage.md`](modules/message-storage.md) §4)                                                                                                                                                           |
| `account_settings` | orchestrator | the room projector: the settings folded from the local account's self room ([`self-room.md`](modules/self-room.md) §3) |
| `message_reactions`                                                                                                         | orchestrator | the message repository's group recompute, inside each write path that can change a winner (insert, verification and ancestry changes, the room fold's authorization changes), and its rebuild after a reprojection run ([`message-storage.md`](modules/message-storage.md) §4)                                                                                                                                                                                                                                                                                                                                                                                 |
| `message_deliveries`                                                                                                        | orchestrator | the delivery tracker                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `read_positions`, `read_tips` | orchestrator | the read state (`ReadPositions`): how far the account has read in each room, from this device and its others ([`mobile/push-notifications.md`](modules/mobile/push-notifications.md) §4) |
| `rooms`, `room_members`, `room_access_boundaries`, `room_relations`                                                         | orchestrator | the room fold, through the room projector's commit (one `RoomFoldStore` transaction for the whole fold output, each table written by its owning store): the `rooms` row (name, type, the genesis `space_id` claim, `default_bits`, `join_policy`, `archived`, `settings_cause_node_id`), every member row (status incl. `INVITED` / `BANNED`, `removal_node_id`, effective `access_bits`, `extra_bits`, `cause_node_id`), the non-`READ` boundaries and a DM's relation (`room_relations`, friends/friends.md §4.2; a block is the other account's `REMOVED` row); GLOBAL membership: the global fold (the GLOBAL room itself is seeded by the schema) |
| `metadata_entries`, `media_refs`                                                                                            | orchestrator | the global projector (account metadata, whole replace per fold commit; `accounts.display_name` is the latest metadata event's "name", else the AddAccount name); the room projector for spaces and rooms (subjects `SPACE`, `ROOM` and `ROLE`, scoped to the control room, whole replace per (subject, scope room) on each control-room commit; `scope_room_id` is part of the primary key and of every read)                                                                                                                                                                                                                                          |
| `pending_syncs`, `pending_sync_candidate_accounts`                                                                          | orchestrator | the sync coordinator                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `sync_attempts`, `sync_declined_devices`                                                                                    | routing      | the message pull processor                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| `device_routes`                                                                                                             | routing      | the router: endpoints it proved, reliability, last seen (a proven endpoint overrides the declared one in `devices`)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `outbox`, `dedup`                                                                                                           | routing      | the router                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| `file_descriptors`                                                                                                          | orchestrator | the file store (`FileStore`): imports, finished receives (`adoptReceived`), deletes (`delete`, `markDeleted`), lost sources                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `file_receives`, `file_receive_chunks`                                                                                      | orchestrator | the receive engine; others change a receive only through its verbs (`FileReceiveControl`)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `pending_file_pulls`                                                                                                        | orchestrator | the file pull coordinator, including the user's download, cancel and delete (`FileUserControl`)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `file_seals`                                                                                                                | routing      | the seal registry: our seals, their deposit round and delivery state ([`envelope-redesign.md`](modules/envelope-redesign.md) §5.2)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| `file_transfers_out`, `file_transfer_chunks`                                                                                | routing      | the transfer engine: every transfer this device sends, ours and relay forwards (§5.3 there)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `file_incoming_seals`, `file_incoming_transfers`                                                                            | routing      | the target side and the relay: seals opened here (written the moment they open) and every hop delivering to us, its `final_target` saying whose sink receives it (§5.4–§5.5 there)                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `file_relay_seals`, `file_relay_chunks`                                                                                     | routing      | the relay door (seal bytes and chunk ciphertext of the hops it relays) and the relay forwards (forgetting a hop when its forward ends) (§5.4 there)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `file_pull_attempts`, `file_pull_declined_devices`                                                                          | routing      | the file pull processor: file-grain state per [`file/design.md`](modules/file/design.md) §9                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `space_rooms`, `space_room_access`, `space_former_owners`, `space_roles`, `role_assignments`                                | orchestrator | the room projector, replaced per space in each control-room commit (`DefaultSpaceRepository.replaceCatalogNow`, inside the fold's single `RoomFoldStore` transaction): the catalog's room links with archive intent, each role's bits per room, the live custom roles (`space_roles`, creation order) with who holds them (`role_assignments`), and the owners who handed the space over                                                                                                                                                                                                                                                               |
| `space_offers`                                                                                                              | orchestrator | the space offer inbox: stores received offers (device-local, one per space and inviter), drops them on dismissal, when the reconciler has written every join, or after `spaceOfferLifetime`                                                                                                                                                                                                                                                                                                                                                                                                                                                            |

Rules:

- The folds are the only writers of state derived from the event chains. Services that act on the user's behalf (add a
  member, remove a device) **publish an event**; they never write the projected tables directly.
- What the router learns about reaching a device (proven endpoint, availability, last seen) is never part of the
  orchestrator's identity model, nor shown as a person's presence. The endpoint a device declared on the chain is identity data and stays with the orchestrator.
- A room's `space_id` is the claim its genesis made, not a reference: there is no foreign key and no `spaces` table.
  Whether a room belongs to a space is the link rule, checked at read from the control room's catalog
  (`orchestrator/space`, [`spaces/spaces.md`](modules/spaces/spaces.md) §C.1).
- The full identity store (`IdentityStore`) is held only by the composition root. Everyone else gets the view
  they need: `IdentityReader`, `IdentityWriter`, `ProvisionalIdentitySeeder`, `LocalIdentityStore`,
  `PeerKeyDirectory`, `DeviceDirectory`.
- Each `.sq` file's generated `*Queries` is used only in its owner's package; `ArchitectureTest` checks it.
  Adding a table means adding a row here and an owner there in the same change.
- Schema changes ship with a migration; the database is the only thing that has to survive a
  rewrite. Migrations (`.sqm`) run with foreign keys off and are checked with `foreign_key_check`
  before they come back on, so a table can be rebuilt in place. The one exception is a structural
  change existing stores cannot migrate from — it must say so in the same change, and those stores
  are then cleared by hand.

### Data types

- **Keys are typed.** Public keys (`SigningPublicKey`, `EncryptionPublicKey`, under `PublicKey` in
  `protocol/identity`) and private keys (`SigningPrivateKey`, `EncryptionPrivateKey`, under `PrivateKey` in
  `crypto/keys`) are separate hierarchies, so a private key can never stand where a wire key is expected. All
  wrap the bytes, compare by content, and never print a private key. Prekey ids are `SignedPreKeyId` /
  `OneTimePreKeyId`. File seal keys are `SealKey` (exactly 32 bytes, never printed) through
  protection and the routing rows. Raw `ByteArray` keys appear only at the wire (codecs, payload classes)
  and inside the ratchet; convert at that boundary.
- **Keyring entries are `KeySlot`s.** Each key the app holds outside the database has one slot; its keyring
  name never changes for an existing slot.
- **One entity per table, named for what it is.** `Account` (with its `AccountDevice`s, in
  `orchestrator/identity`) is the stored account; `AccountIdentity`/`DeviceIdentity` are what an account or
  device presents about itself (carried in bootstrap payloads), and a stored entity contains its identity rather
  than duplicating it. Public and private halves are separate types:
  `SignedPreKey` is what peers see, `LocalSignedPreKey` adds our private half. No `Row`/`Record` suffixes.
- **Generated SQLDelight classes never leave their store.** Column adapters map columns straight to these
  types where they can.

## 5. The composition root

The composition root (`wiring`) builds the core in two phases, each built fresh on every start:

- **Vault** (`VaultGraph`): what exists as soon as the data directory is open, before any local identity —
  config store, key store, database, the identity store with `LocalIdentity`, `LocalKeys` and `PeerKeys`,
  provisioning. Boot diagnosis and the
  first half of setup run against it. Tor needs none of these, only its config, so the vault also owns the Tor
  backend and lets it start connecting while the stores open (`TorBackend.startAhead`); when no node follows, the
  orchestrator ends that (`Vault.leaveNetwork`).
- **Node** (`NodeGraph`): everything that needs the local identity — stores, crypto sessions, protection,
  transports, the router, the DAG, the folds, sync, onboarding and the runtime services. Its constructor only
  wires; `start()` starts the parts in dependency order.

The orchestrator never constructs anything. It declares what its lifecycle needs (`NodeAssembler`, `Vault`,
`Node` in `orchestrator/boot`), and `wiring` implements those. The public entry point
`OrchestratorFactory` lives in `wiring`; each platform (JVM, Android, iOS) gives it a `Platform` (keyring,
database driver, network monitor, media stack (`MediaNative`), logger, the system's
record of how earlier runs ended, config watcher, file access).
The common `expect class` declares only `create()`: each platform's class has its own constructor for what that
platform needs (the desktop: data directory, node mode and the dev options; Android: a `Context` and the data
directory; the relay's key file and the log level), and the GUI's platform entry point (`main.kt`, Android's `YapYapApplication`, `MainViewController`)
builds it and hands it to `YapSession`. Code that runs on both JVMs (the desktop's and Android's) lives once, in `jvmCommonMain`;
the GUI's that draws through Skia (the desktop and iOS) in `skiaMain`.

- **A platform supplies primitives, never components.** The common wiring builds every backend from them and
  picks loopback stand-ins (`LoopbackTransport` is a run mode, not a platform difference).
- Platform code takes one of two shapes. A choice that needs no runtime input and is never swapped is an
  `expect fun` inside its own package (the Tor resource loader, `wiring/torFetcher`). One that needs an input from the app (an
  Android `Context`, the keyring namespace) or that tests must replace is a `Platform` member. A relay differs only
  in inputs: `JvmPlatform` takes its keyring (the key file) and its log output from the factory, and the wiring
  builds no media stack in `HEADLESS_RELAY` (a `NoWebRtcTransport` stands in for the direct path).

- `DefaultOrchestrator` is the lifecycle only: lock, boot diagnosis, setup, start/stop, reset, and the
  public state flows.
- Setup is split around node assembly: `LocalSetupPreparer` provisions the identity on the vault, and
  `LocalSetup` finishes the chosen path on the running node (`orchestrator/onboarding`).
- **Components subscribe to their own inputs.** A component that reacts to another's flow takes that flow (or
  its owner) in its constructor and collects it in its own `start()`. The composition root contains no
  `launch`/`collect`; the only collectors in the lifecycle mirror the node's flows into the stable public ones.
- Each component takes its dependencies through its constructor as interfaces; no service locators, no
  `lateinit` wiring after construction. Something that needs a value only known at runtime (the local device
  id) is built after that value is resolved, not patched in later.

## 6. Delivery model

Effectively-once delivery rests on the **pull path**, not the push path. Every sent message is appended to the
local DAG first; pings advertise DAG tips (frontiers); peers pull what they miss with sync requests. The outbox
push (dispatch + ACK/NACK retry) is a latency optimization — a deferred or expired push is a latency problem,
never a loss.

A **push wake** (FCM or UnifiedPush, [`mobile/push-notifications.md`](modules/mobile/push-notifications.md)) sits on top of
both paths and is a latency optimization too. It carries no content and confirms nothing: it only boots a sleeping
device, which then pulls what it missed. A wake that reaches nobody is a latency problem, never a loss: the device syncs
at its next periodic run or start. Only content the user would be told about asks for a wake (a text message to another
account, a call starting to ring); the orchestrator decides that, and the router never looks at the content to guess it.

A wake is owed once a message could not be handed to the phone directly, unless a desktop of the same account confirms
it (`outbox.push_wake`, so it survives a restart). It ends when the phone links. Until then the gateways that can reach
the phone are asked in turn: one that declines, stays silent, or whose push brought no phone in time makes way for the
next, and one whose push the service took is not asked again until something new is owed. While no gateway that reaches
the phone was linked for a minute, the account shows in `Push.unwakeableAccounts`, and the GUI says so in its DM.

A desktop that confirms a message takes responsibility for it, so nobody wakes the account's phones for it. When its
user is away, or leaves with the message unread, the desktop has the phones woken itself, by the user's "Notify my
phone" setting, through the same `PushWakes`. A phone woken by push alerts; one that synced by itself stays quiet while a
desktop of the account says its user is active.

- Sync is split along the same line as everything else. The orchestrator owns **what** is missing, which
  accounts may hold it, and what may be served to whom (`pending_syncs`, the serve gate). The router owns **asking**:
  which candidate device, when, and carrying the request and reply. It reads the content through
  `SyncPayloadProvider`, an interface it declares and the orchestrator implements, and the orchestrator hands
  it each sync with `MessageCarrier.startSync`. Only candidate devices with an open link are asked; with none, their
  links are nudged and the sync is asked the moment one comes up. Each attempt is one sync request sent
  through the outbox with a short lifetime (`syncAttemptTimeout`). A `DECLINED` NACK rules that device out for
  the sync; expiry or any other NACK only moves it behind the other candidates, and the next one is asked at
  once. An ACK leaves the backoff to schedule the next attempt. A sync ends only when its pending sync does.
- The router owns pings as a mechanism (liveness, link adoption, availability). The frontiers inside a ping
  come from the orchestrator (`FrontierSnapshotProvider`, per account), and received frontiers go back to it
  per account; what they mean (new syncs, reopening declined ones, re-pushing a removal) is decided there.
- A frontier can name a room this device has never seen (e.g. a device just added to an account that is already
  in rooms): the room gets a provisional `UNKNOWN` row, as on ingest, so a sync row can be created, and the
  room's own history fills it in.
- Sync rows die when their target arrives in any state (`Inserted` or `BecameOrphan`): an arrived orphan's fetch
  is satisfied and its missing parents get fresh rows. This keeps out-of-order delivery (normal for
  store-and-forward) from leaking sync rows.
- **Device roles and audiences.** The router knows each device's `DeviceRole` (`RELAY` for a headless relay,
  `USER` for the rest) and fans a send out to the devices its `Audience` includes. The orchestrator picks the
  audience per payload in one place (`audienceOf`: GLOBAL → `EVERYONE`, any room → `USERS`); typing, call presence,
  file seals, space offers, read state and direct links are always `USERS`. A relay is pinged with the GLOBAL frontier only and
  served GLOBAL only, and a room node authored by a `HEADLESS` device is `REJECTED`.
- Repair that follows from content (e.g. re-delivering a removal node to a device whose ping shows it never saw
  its removal) is decided by the orchestrator and sent through the router as an ordinary payload.

### Outcomes and delivery state

- Every outbox entry that someone waits on carries a tag saying what it is for (a message push, a bootstrap
  packet, a sync attempt, a file transfer: `FILE_TRANSFER` for every transfer we send, ours and relay
  forwards alike, `FILE_REQUEST` for REQUESTs). The tag carries its owner's typed correlation id (a `MessageId`, a
  `SyncId`, a `TransferId`) in the packet's own row, or none when the owner correlates by packet id. However the
  entry leaves the outbox — ACK, terminal NACK, expiry —
  the outcome is reported once, by tag, to whoever waits on it. New outbox traffic that needs its outcome gets
  a tag; it does not add another callback path. The due query loads only ids, targets, tags and retry classes (never
  blobs), claims non-file rows first, hides targets already at their per-target in-flight cap, and
  FILE chunk rows retry at their own flat delay (`FLAT`) instead of the message
  backoff (`STANDARD` for OFFERs and REQUESTs, which keep the message schedule), and never while the link that took
  them still confirms the ones before them (docs/modules/file/design.md §6.2).
- Relay backup is a message mechanism: a message row owing one (`RelayBackup.PENDING`) gets the same
  routing header and content in a new envelope to each relay the reliability policy returns — no link at
  claim time, a retry, no ACK within `relayBackupAfter`, or the router stopping — once, and the copy keeps the
  original's expiry. With no relay to use it stays owed. A stop makes the copies still owed, however recent the
  message, and waits (`closingHandOverBudget`) until each message is confirmed by its recipient or one relay, and the
  wakes phones are owed are answered (a desktop that has not confirmed by then no longer holds its phone's wake
  back). Files never use it: a seal's direct transfer deposits its remainder itself when
  its peer looks gone (before the OFFER lands: no link or no ACK in time; after: no link, its link closing, or no chunk
  ACK at all for `chunkAckTimeout` — never one slow chunk), one round per seal, the same seal at every
  relay, and a forwarding relay never re-deposits (one relay hop, ever). See
  [`envelope-redesign.md`](modules/envelope-redesign.md) §5.4. A device that does not relay for others
  (`relayForOthers`, a user setting, off by default on phones) reports an availability of 0 on its pings, which the
  policy reads as opted out.
- Upward, the router reports only push-path ACKs, per account (`MessageCarrier.deliveries` for messages,
  `BootstrapCarrier.deliveries` for bootstrap packets). An ACK proves delivery;
  its absence proves nothing, since relays and the pull path never ACK to the original sender.
  A ringing call is the one exception: its presence asks for an ACK, reported per account as `CallInbound.RingReceived`,
  so that the caller hears the dialing tone only once a device of theirs has the call.
- What the user sees is the orchestrator's: the delivery tracker records an account as holding a message on
  a push ACK, or when that account's ping frontier descends from the message (which covers relay and sync
  delivery). There is no "failed" state while the pull path exists — only "not known delivered yet".

### Protection verdicts

`ProtectionDisposition` is two-valued:

- `PERMANENT` — these bytes are dead (bad signature, violation, corrupt, or already opened).
- `DEFER` — prerequisites missing (session/identity not ready). There is no "retryable" protection verdict:
  retry policy is owned by the outbox.

### Inbound and outbound dispositions

- `DEFER` is silent by design: no ACK, no NACK, dedup row cleared, so the sender's resend is processed fresh
  once the prerequisite lands. A NACK here would either replay a stale verdict for later duplicates or falsely
  ACK the packet through the duplicate-replay path.
- `ACK` means processed — never sent before a successful decrypt-and-handle. Content opened before (a
  ratchet replay: the same content by two routes) is `ProtectionException.Duplicate`, and is ACKed: it was
  processed when it was first opened. The `dedup` row of a message keeps the id of the content it opened, which
  recognises a copy that comes after the ratchet moved on.
- Every envelope is signed by its hop's source. A known source's signature is checked before dedup and
  before any handler; a packet that fails it is dropped unanswered. Only BOOTSTRAP (its content carries its
  own authentication) and the bootstrap dispositions below get through from a source we have no key for.
- A DAG node's verdict (`VerificationState`) judges the node, not the room's policy: `REJECTED` is proven forgery or
  malformed bytes of a kind and body version this device knows (sticky); `PENDING` waits for an author or ancestry;
  `UNSUPPORTED` marks an authentic node this device cannot fully read where the fold might read it (unknown event kind
  or body version, unknown node type; relevance is per DAG, and a forgery among them is still `REJECTED`). Such a node
  is stored, advertised and served, never folded, never chainable, and
  re-judged after an upgrade. Content the fold never reads stays `VERIFIED` and chainable as `UNREADABLE`
  (`docs/modules/spaces/spaces.md` §C.10).
- A DAG node's bytes are fixed by its author (see `docs/modules/message-storage.md` §1): a decoded `DagPayload`
  remembers its received bytes, `encode()` returns them verbatim (storage, sync and relaying never re-encode),
  and author signatures are verified over `signedBytes()`, the received bytes before the signature field.
- The sender owns a message until it decrypts on the receiver: there is no inbound hold queue; the sender's
  outbox retry is the only recovery path for undecryptable packets.
- A received NACK's meaning is a pure function of its reason, decided in one place in the router. Terminal
  reasons (`PERMANENT_PROTECTION_FAILED`, `DECODE_FAILED`, `UNSUPPORTED_TYPE`, `EXPIRED`, `DECLINED`) delete
  the outbox row; `WRONG_TARGET` keeps it (endpoint reconciliation self-heals). An unrecognized reason never
  deletes — never act destructively on confusion with a newer peer.
- Outbound `DEFER` (session not ready at protect time) surfaces as a deferred device count in the router's
  account report. The message stays in the DAG and delivery falls back to the pull path; the orchestrator shows
  that member as pending, never as failed. There is deliberately no staging table: epoch-1 encryption
  self-bootstraps, so the remaining defer windows are round-trip-scale races the pull path covers.
- The outbox has no processing round: each due entry is claimed (attempt and next retry recorded first) and sent
  on its own, so a slow send never delays what is queued behind it. In-flight sends are capped globally and per
  target. Sends never open a connection: an entry whose peer has no open link waits for one, with two exceptions.
  Bootstrap packets with an explicit endpoint are the first: Tor dials a stream for them on demand. Large-file
  fetches are the second: the requesting device opens a WebRTC session (signaled over Tor) and pulls the bytes
  on a dedicated data channel, which never touches the outbox, the envelope pipeline or Tor payloads. The rule
  covers outbox entries. Fire-and-forget SYSTEM packets never enter the outbox: a ping or a log-off
  takes an open link to its target, and with none Tor dials a stream on demand (`SystemSender`). A typing
  indicator, call presence, what the account's own devices tell each other (`OWN_DEVICE_STATE`) and what a user is shown as
  (`SHOWN_STATUS`) go only over an open
  link, or not at all. An ACK or NACK answers over the link
  the packet came in on.
- Unknown devices: an ACK/NACK from a device with no row is accepted only when it refers to a bootstrap packet
  in our outbox addressed to exactly that device (a recovering device can't verify its sponsor's hop signature yet;
  the unguessable packet id authenticates the reply). It is never answered. Accepted bootstrap ACKs are
  reported to the orchestrator per target device (`BootstrapCarrier.deliveries`) so onboarding can show
  "request delivered"; packet ids never leave the router.

## 7. Identity and keys

- Identity lives in the global chain: accounts and devices, each with signing and encryption keys. The global
  fold projects it into `accounts`/`devices`.
- The account signing key exists only on the account's first device (genesis, new account, or recovery-key
  import). A device added to an existing account never holds it: it starts on a key-less stand-in local account (under a
  random id of its own), and when the fold confirms the device under its real account, that account
  becomes the local one (the stand-in and its memberships fold into it).
- **A device writes nothing until the global fold confirms it** (its own Add event folds, so it holds everything its
  sponsor knew): the DAG engine refuses every room append (`DagException.LocalDeviceUnconfirmed`), the global
  projector every GLOBAL publish but the genesis, and each service maps that to its not-ready refusal. The GUI is
  read-only meanwhile, from the local device's `provisional` flag.
- Device identity keys are immutable; there is no identity-key rotation.
- Private keys are reached only through `LocalKeys`; peers' public keys through `PeerKeys`, which throws on a
  missing record rather than returning a partial one.
- Private keys and the database master key live in the OS keyring, outside the data directory. Deleting the data
  directory therefore leaves keys behind; a freshly created database can't own any of them, so boot deletes
  them and goes to setup. A reset deletes everything in the data directory except the held `app.lock`; one a
  relay does by itself also keeps the owner's `userSettings.toml` and `services.toml`.
- On macOS all keys share one Keychain item (`MacKeychainKeyringSessionFactory`): an ad-hoc signed build is a new app to
  macOS, which asks the user about every item again after each update.
- The database is encrypted with the keyring-held master key.
- A headless relay keeps them in a key file instead (`FileKeyringSessionFactory`, mode 0600, rewritten atomically),
  also outside the data directory: whoever has the whole disk has its keys.
- The secrets of a service this device hosts, such as a push gateway's Firebase service-account key, are in
  `services.toml` in the data directory (owner decision, 2026-12-23): its owner may write it by hand, and a relay's keyring
  is a file too. The app writes it readable by its user only. The key is never in the database, the chain or a log; the
  chain carries only the project's four public identifiers. A push target's FCM token, or its WebPush endpoint with
  the `auth` secret, lets anyone push to the device, so it is never printed.
- E2EE design, conscious trade-offs and the open backlog: [`e2ee.md`](modules/e2ee.md).

## 8. Feature status

Working:

- Tor transport with long-lived streams, self-recovery and reachability checks; WebRTC data channels with
  signaling over Tor, and over the session's own channel once it is up.
- Router: outbox with retries, relays/store-and-forward, ACK/NACK, dedup, link keeping, pings, availability.
- 1:1 E2EE (X3DH + Double Ratchet) for messages and WebRTC signaling.
- Global chain (accounts, devices, admin roles), rooms with a membership fold, the message DAG and sync.
- Reactions and pins as DAG nodes in every room: one winner per author, target and key converges on every device
  (`message_reactions`); pins are validated by the room fold against the author's `PIN` bit, and the core serves marks
  and the pinned list to the
  message windows. The desktop GUI shows reaction chips and a pinned panel, debouncing toggles to their net change.
- Room access in every room: statuses `INVITED` and `BANNED`, the access bits `READ` / `WRITE` / `REACT` / `PIN` with
  per-room defaults, per-member extra bits and the `archived` setting, a concurrency rule in which a narrowing beats a
  concurrent widening, and a per-bit render predicate in SQL ([`room events.md`](modules/room%20events.md) §12,
  [`message-storage.md`](modules/message-storage.md) §4).
- Spaces: a control room per space, a catalog of linked rooms, a pure desired-state function and
  a reconciler that writes the room events, invitation offers pushed point to point, and `runtime.spaces`
  (`SpaceService`); `MessagingService`, `RoomService` and `CallService` follow the effective bits ([
  `spaces/spaces.md`](modules/spaces/spaces.md) Module C). Custom roles with per-room bits, member management, join policy,
  archive, categories, space pictures and leaving with a successor work in the GUI. An owner who loses every device
  without a recovery code leaves the space unarchivable.
- Onboarding by invite, adding devices, recovery.
- Account metadata (profile name, free-text fields, avatar and background) on GLOBAL: the fold commits the latest
  `UpdateAccountMetadata` whole, the budgeted text fields are projected on receive, and the hot images move through the
  file machinery.
- Small-file transfer on seals and hops: a file sealed once per target device, a direct transfer, a
  deposit of the same seal at relays when the target looks gone, relays forwarding whole deposits,
  the REQUEST/serve pull path, the receiver gap trigger and the receive engine with the file store; large files
  pull-only over WebRTC data channels
  (fetch protocol, no envelopes, no keys — DTLS plus the block list — and the receive engine shared with small files).
- Friends and DMs ([`friends/friends.md`](modules/friends/friends.md)): one frozen `DIRECT` room per account pair with a
  pair-derived id, minted by the first write of either side; one relation state per pair folded inside it
  (`room_relations`), served by `runtime.friends`; silent blocks on the removal machinery; the GUI places rooms into
  Main / Message requests / Blocked from the room details' content flags and the relations.
- The self room ([`self-room.md`](modules/self-room.md)): one room per account with itself, for notes and the account's
  private settings (archived, muted and pinned rooms, the order of the spaces, friend request settings), folded into
  `account_settings` and served by `runtime.accountSettings`.
- Compose desktop GUI. Closing its window keeps the node running in the tray, on Linux, Windows and macOS
  ([`gui/10-windows.md`](modules/gui/10-windows.md) §0.1), and it can start there with the computer.

Not done yet. What to build next is in the [GitHub issues](https://github.com/kswiorek/YapYap/issues), labelled `greenfield` (needs a design
first) or `brownfield` (fits what exists); this list is the state of what is partly built:

- Editing and deleting messages: the menu entries only say that they are coming.
- Dropping files onto the chat: the desktop only, no mobile device has a drop target.
- File transfer soak and test matrix (multi-GB fetches with forced drops, receiver restarts).
- Audio/video media: designed in [`av/design.md`](modules/av/design.md); call presence works (`runtime.calls`: who is in
  each room's call, ringing, join and leave) and so does the call log (`Call` DAG nodes, read into
  `MessageDisplayItem.Call`); calls carry audio with device choice, mute, deafen, push-to-talk and a speaking
  indicator; camera and screen share work on the desktop (with desktop sound) and on Android (without), behind the `voice`/`video`/
  `screenShare` capabilities (on). On webrtc-java 1.0.2 they also have per-user and stream volume, a stream
  viewer (focus, whole window, pop-out window; a small window over the rest of the app, on Android over other apps),
  encoder tuning (the GPU's codec, a video quality and data limit each side sets and presence negotiates) and voice
  activity ([`av/plan.md`](history/av/plan.md) 3.14–3.17; their two-node checks by hand are left). Android's
  calls have no voice detector (the capability is off there);
  iOS media is not built, and its GUI shows no calls (`voice` is off).
- Mobile: the core runs on Android (Keystore-backed keyring, SQLCipher for Android, a network monitor on the default
  network's callback; CI keeps the app building), so a desktop and an Android device onboard each other and message over
  Tor, and over a direct WebRTC link once one is up (a large file came over one in mobile plan Phase 7). The session
  lives in the `Application`, and messages raise notifications that open their room. The user picks the background mode:
  push (the default for a new install: periodic, and a push wake boots the node too, in an expedited WorkManager job
  with the node service beside it), periodic (off screen the node runs only until it is idle: 30 seconds without traffic a user
  would miss, by the runtime's `activity`; WorkManager boots it again every 15 to 45 minutes) or always on (while the
  node is Running a foreground service, `specialUse`, keeps the process alive, also in Doze, and starts it again after a
  reboot or an update). Only the push mode registers for push. Phones don't relay for others unless their user turns it
  on. The shell adapts to the window's width class: on a phone a top bar, bottom navigation, a drawer for the rail,
  sheets, and the chat as a pushed screen with system back (Esc on the desktop); on a narrow tablet the rail beside one
  pane ([`gui/02`](modules/gui/02-layout-and-adaptive.md) §2–3). On touch a long-press opens a message's actions as a sheet, the
  composer has a send button and stays above the soft keyboard, and the emoji picker is a sheet on a phone. Files are
  picked, opened and saved through the system's picker, viewers and save dialog, and come in from other apps' share
  sheets; on touch a long-press on an attachment offers Open and Save a copy, and a tap shows a playing video's
  controls. Voice and video calls work on Android, with the phone's echo canceller, the output picked beside the call controls
  (earpiece, speaker, headset, Bluetooth), a call that goes on with the screen off (the node service records as a
  `microphone` service), and a ringing call notification while the app is off screen. The Android release build is
  minified by R8 and signed with a key kept out of the repository. It comes in two flavors: `play` (FCM and UnifiedPush)
  and `foss` (UnifiedPush only, no Google services). A version tag builds an APK per flavor and ABI, plus a universal
  one per flavor, and attaches them to the GitHub release (`android-release.yml`, mobile plan Phase 9); the pushed tag
  sets the release version. Push wake-ups are built in the core (wire types,
  fold, senders, the router's wakes and gateway, and `runtime.push`), received on Android and set up in Settings. No
  wake has been delivered on a real phone yet. The redesign of December 2026 is built
  ([`mobile/push-notifications.md`](modules/mobile/push-notifications.md)), but for the setup flow that joins another member's
  Firebase project. The values it starts from wait for the real-phone runs. Mobile state, history, ground rules and what
  is left are in the single [`mobile/plan.md`](modules/mobile/plan.md) (Android).
- iOS: messages and files are written, for an app signed with a free Apple ID; what has been seen working on a phone, and
  what has not, is ticked in [`greenfield/ios.md`](greenfield/ios.md). The node runs while the app is on screen; off it, the
  Bark app can tell the user that messages wait ([`greenfield/bark.md`](greenfield/bark.md)), seen working on a phone.
- Headless relay ([`headless/plan.md`](modules/headless/plan.md)): the `:headless` module runs the core in
  `HEADLESS_RELAY` mode without WebRTC, the media stack or the OS keyring (a key file instead), joins its owner's
  account as an added device through a terminal QR, and takes a few verbs over a Unix control socket. Relays get
  only the global chain and relay copies (device roles and audiences, §6); relayed messages are held to the pledge
  when they arrive. Any device can offer a STUN/TURN server to the network (`SetDeviceServices` on the global chain,
  three settings under Services); new WebRTC sessions use the offered servers after the configured ones. It ships as
  `.deb`/`.rpm` packages that update themselves by a timer, and as a container image (also the base of a Home
  Assistant add-on); measurements on constrained hardware are in the plan.
- Updates ([`updates.md`](modules/updates.md)): the core reads the release feed over Tor (`OrchestratorRuntime.updates`); dnf
  updates the Fedora desktop, the app runs the Windows MSI itself, macOS and Android only show a notice. Not yet
  checked on Windows, arm64 or with a real release.
- Metadata minimization beyond the current observability profiles (desirable, not a v1 blocker).

## 9. Writing new code

1. **Pick the layer by vocabulary.** If the code talks about rooms, members, messages or accounts, it is
   orchestrator code. If it talks about devices, envelopes, retries or links, it is router code. If it only
   moves bytes, it is transport code.
2. **Check the dependency table.** If you need something from a higher layer, declare an interface in your own
   package and let the higher layer implement it.
3. **Check data ownership.** Write only tables your layer owns; read others through a read-only view your
   layer declares. If identity or room state must change, publish an event and let the fold write it.
   Use the typed keys, ids and entities (§4, data types), not raw bytes and strings.
4. **Wire it in the composition root**, with constructor-injected interfaces.
5. **Wire types go in `protocol`.** A new envelope or payload gets a codec with round-trip tests and an
   observability profile if it adds routing metadata. A DAG body layout change is a new body
   version with its decoder kept (`docs/modules/message-storage.md` §2).
6. **Respect the delivery contract** (§6): never ACK before handling, never NACK a `DEFER`, never delete on an
   unknown reason.
7. **No extensions on our own types.** Behaviour of a type defined here is a member of that type, or a plain
   function taking it as a parameter; extension functions and properties are for types we do not control (stdlib,
   Compose, libraries).
8. **Keep the docs honest.** A change that moves a rule in this guide updates the guide in the same change;
   mechanism details go in the layer's own doc.
