# Router decomposition guide

This document tracks the split of `DefaultRouter` into focused collaborators.

The public `Router` is a lifecycle (`start` / `stop` / `isRunning`) plus one service per concern, each a narrow
interface in `routing/router` (files: `routing/file/port`):

| Service            | Members                                                                                                                                       |
| ------------------ | --------------------------------------------------------------------------------------------------------------------------------------------- |
| `MessageCarrier`   | `sendMessage`, `incomingMessages`, `deliveries`, `sendTypingIndicator`, `typingIndicators`, `frontiers`, `startSync`, `endSync`, `reopenSync` |
| `BootstrapCarrier` | `sendBootstrap`, `bootstrapPackets`, `deliveries`                                                                                             |
| `Presence`         | `accountStatuses`, `show`, `localTransportStatus`, `directLinkStatus`, `activity`, `localTorEndpoint`, `announceOnline`                       |
| `FileCarrier`      | `pushFile`, `cancelFile`, `sendState`, `startFilePull`, `abortLargeFile`, `endIncoming`, `fileEvents`                                         |
| `CallCarrier`      | `sendPresence`, `inbound`, `setOutgoingMedia`, `inboundStreams`, `connections`, `audioLevels`                                                 |

The message service owns both directions: push (send, typing, receipts) and pull (asking for and serving missing
history — the former separate sync service). Its cross-layer content ports live in `routing/message/port`.

Orchestrator components take only the services they use. The file machinery (seal registry, transfer
sessions, relay door and forwards, the large path, the pull loop, inbound face) is assembled in
`routing/file/FileService`, which *is* the `FileCarrier`. The router
builds it from its shared kernel and the orchestrator ports/stores wiring passes in; the router routes FILE
packets and outcomes to it. No other file assembly layer exists.

## Goal

`DefaultRouter` is now a thin orchestrator that composes single-responsibility classes, matching the existing
`routing/outbox` and `routing/policy` packages.

## Target package layout

```
routing/
  router/                 Router + one interface per service; DefaultRouter (composition +
                          lifecycle); RouterConfig, TransportLimits, FileLimits, RoutingTypes
                          (context + vocabulary), RouterLifecycle, OutcomeMailbox,
                          LocalTransportStatus, DirectLinkStatus (public, folded here)
  inbound/                InboundEnvelopeHandler, InboundEnvelopeProcessor, and the two
                          kernel-owned family handlers: SystemInboundHandler, SignalInboundHandler
  outbound/               EnvelopeDispatcher, OutboxProcessor (incl. relay copies), RetryLoop,
                          SystemSender, WebRtcSignaler
  presence/               PresenceService, PingProvider, PeerAvailabilityRegistry, ShownStatusService
  link/                   PeerLinks (device-keyed links over every transport), TorPeerSessions, LinkedStateTeller and
                          LinkedStates (a state devices tell each other over their links)
                          (Tor's endpoint-keyed sessions re-keyed by device id), LinkKeeper
  policy/                 outbound/relay/sync policies
  candidate/              shared candidate-asking loop: CandidateStrategy (what every loop
                          plugs in, including its CandidateLedger), OutboxAttemptStrategy (the packet half, carried by the
                          outbox executor), CandidateRequestCore (engine: outbox attempts
                          for syncs and small files, calls for large files and push wakes)
  store/                  routing-owned stores, OutboxTag (sealed, typed ids), PacketStoreMaintenance
  message/                MessageService (+ inbound face, pull processor, messenger, ports)
  bootstrap/              BootstrapService (+ sender, inbound handler)
  file/                   FileService (+ port/, seal/, transfer/, relay/, inbound/, large/)
  call/                   CallPresenceService (+ handles, inbound face, port/)
  own/                    OwnDeviceService: activity and declined calls between the account's own devices
```

Presence (`routing/presence`) pings every linked peer each `pingInterval`, carrying our room frontiers and our
self-reported availability: the uptime score `PeerAvailabilityRegistry` keeps, or 0 when `RouterConfig.relayForOthers`
is off. `DefaultRelaySelectionPolicy` blends each peer's report with the score it measures itself (geometric mean),
so a reported 0 opts that peer out of relaying. `relayForOthers` is a user setting whose default the composition
root picks by device type (`wiring/runtimeDefaultsFor`): off on phones (Android, Apple), whose battery and mobile
data relaying would spend, on elsewhere. Until a peer's first ping after it restarts, it judges us by its measured
score alone, so an opted-out phone may still be handed a deposit in that window.

The call service (`routing/call/CallPresenceService`, the `CallCarrier`) carries call presence ([
`av/design.md`](av/design.md) §4.2–§4.3): it fans a `CallPresence` SYSTEM packet out per account over open
links only (the local account's other devices included, never this device), hands inbound presence up per
sending device under an opaque `CallHandle` it mints (with the device's identity id for display), turns a
`LOG_OFF` from a device that sent presence into `CallInbound.LoggedOff`, and on every link-up sends the peer
the snapshot the orchestrator supplies through `routing/call/port/CallPresenceSnapshotProvider`. It never
interprets the room. Its media part (`CallMediaRouter`) keeps the orchestrator's outgoing routes applied on the WebRTC
sessions (`setOutgoingMedia`), and tags every stream the transport receives with the sending device's handle
and its role (`SourceKind`: mic, camera or screen, from the sender's track id; video with no known role is
ignored) (`inboundStreams`), so the orchestrator can tell whose stream it is without learning the device's address. It
also
reports, per handle, how the session carrying that device's media stands (`connections`: connecting, connected, or
failed after an open timed out) and, while sessions carry media, their audio levels read from WebRTC statistics
every `callStatsInterval` (`audioLevels`), and, only while the voice gate's loudness check collects it, our
microphone's level from one such session every `callInputLevelInterval` (`inputLevel`, 20× a second).

## Architecture

```mermaid
flowchart TB
    subgraph facade [DefaultRouter]
        lifecycle[start/stop + coroutine jobs]
        API[services: messages, bootstrap, presence, files]
    end

    subgraph inbound [inbound]
        IEP[InboundEnvelopeProcessor]
        AR[AckResponder]
        MH[MessageInboundHandler]
        SH[SignalInboundHandler]
        SYH[SystemInboundHandler]
        FH[FileInboundHandler]
    end

    subgraph outbound [outbound]
        OM[OutboundMessenger]
        OP[OutboxProcessor]
        WBS[WebRtcSignaler]
    end

    RC[RoutingContext]
    ED[EnvelopeDispatcher]
    ORL[RetryLoop]

    facade --> RC
    AR --> ED
    OM --> ED
    OP --> ED
    WBS --> ED
    IEP --> AR
    IEP --> OP
    OM --> OP
    OP --> ORL
```

## Completed steps

### Step 1: `RoutingContext` + `EnvelopeDispatcher`

**Files:** `routing/router/RoutingTypes.kt` (context), `routing/outbound/EnvelopeDispatcher.kt`

`RoutingContext` is the ambient routing world, built by the composition root (`NodeGraph`) and handed
to `DefaultRouter` as one constructor parameter: who we are (`localIdentity`, `localDeviceId`), the
device world (`devices`), how we reach peers (`torTransport`, `webRtcTransport`, `peerLinks`,
`transportLimits`), sealing (`envelopeProtections`), time and rules (`clock`, `routerConfig`).
It carries **no** stores, engines or policies: routing-owned state (`routes`, the packet
deduplicator, the outbox) and everything routing builds are explicit dependencies of their owners.

`EnvelopeDispatcher` is the single send path for Tor vs WebRTC:

- `dispatch(envelope, transport)` — used by outbound send, outbox retries, ACK/NACK, and WebRTC signaling
- resolves a peer's Tor endpoint through the `DeviceRouteStore` it is handed

### Step 2: `AckResponder`

**File:** `routing/inbound/AckResponder.kt`

Owns inbound reply envelopes:

- `sendAck(...)`
- `sendNack(...)`
- `sendDispositionForDuplicate(...)`

Uses `EnvelopeDispatcher` to send protected `SYSTEM` envelopes. `InboundEnvelopeProcessor` delegates ACK/NACK to
`AckResponder`.

### Step 3: Per-type inbound handlers

**Files:** `routing/inbound/handlers/*.kt`, `routing/inbound/InboundEnvelopeHandler.kt`

- `MessageInboundHandler` — decodes/opens messages, emits to `Router.incomingMessages`
- `SignalInboundHandler` — opens WebRTC signals (arriving over Tor or the session's own channel)
- `SystemInboundHandler` — decodes/opens system payloads, returns `SystemInboundResult`
- `FileInboundHandler` — stub until Sprint 5

Inbound protection failure mapping lives in `routing/inbound/InboundEnvelopeHandler.kt`. System message outcomes use
`SystemInboundResult` in `RoutingTypes.kt`.

### Step 4: `InboundEnvelopeProcessor`

**File:** `routing/inbound/InboundEnvelopeProcessor.kt`

Owns the inbound pipeline and transport ingress wrappers:

- `handle(envelope, transport)` — dedup → expiry → target check → handler dispatch → ACK/NACK (or `SystemInboundResult`
  effects for SYSTEM)
- `handleTorInbound(...)` — Tor endpoint learning + processing
- `handleWebRtcInbound(...)` — WebRTC envelope processing

### Step 5: `OutboxProcessor`

**File:** `routing/outbound/OutboxProcessor.kt`

Owns outbox retry orchestration and the internal `RetryLoop`:

- `processDue()` — prune expired, dispatch due entries in parallel, wake loop
- `runIn(scope)` — start the retry loop **and the outbox's own input subscriptions** (link-ups on
  either transport, peer-online events), all under one group job, called from `DefaultRouter.start()`
- `onWebRtcSessionConnected(peerId, sessionId)` — accelerate retries for peer
- `onDisposition(packetId, nackReason)` — the single exit for answered entries (ACK, or a NACK already judged
  terminal): removes the row and reports its outcome (applied by `InboundEnvelopeProcessor` on
  `InboundSideEffect.OutboxDisposition`). Expiry is the other exit, in `processDue()`.
- `outcomes` — how each tagged entry left (`OutboxOutcome`: acked / nacked / expired); `DefaultRouter` routes
  them by `OutboxTag.Kind` to the `OutcomeConsumer` that owns the kind (message ACKs to `MessageCarrier.deliveries`
  by message id, bootstrap ACKs to `BootstrapCarrier.deliveries` by target device, sync attempts to
  `MessagePullProcessor`). A tag carries its owner's typed correlation id (`Message(MessageId)`, `Sync(SyncId)`,
  `FileTransfer(TransferId)`), stored in the same row as the packet; `Bootstrap` and `FileRequest` carry none (file
  REQUESTs correlate by their packet id on the pull-attempt row)
- `enqueueAndWake(envelope, nextRetryAt, tag = …)` — enqueue outbound send + wake loop (used by `OutboundMessenger`, `BootstrapSender`, `MessagePullProcessor`)
- `recordSendAttempt(packetId, nextRetryAt, now)` — record dispatch attempt after immediate send
- `wake()` — notify retry loop

- `enqueueRelayCopyAndWake(envelope, nextRetryAt, budgetBytes)` — store a message relayed for another device within
  the message share of the relay pledge, evicting the relay copies that expire soonest; false (the transit is
  `DECLINED`) when it alone is larger than the share (`MessageService.onRelayCopy`)

`OutboxProcessor` owns the dispatch/retry path over `PacketOutbox`; the file machinery (`FileService`,
the transfer actors) uses `PacketOutbox` directly for its tag-shaped lookups and deletes.

### Step 6: `OutboundMessenger`

**File:** `routing/outbound/OutboundMessenger.kt`

Owns outbound message send:

- `sendMessage(account, payload, forceTransport)` — peer fan-out, protection, outbox enqueue via `OutboxProcessor`,
  immediate dispatch
- Outbound protection failure mapping in `OutboundMessenger`

`DefaultRouter.messages.sendMessage` delegates here after the started check.

### Step 7: `WebRtcSignaler`

**File:** `routing/outbound/WebRtcSignaler.kt`

Owns outbound WebRTC signaling:

- `signal(signal, overSession)` — protect the signal envelope and dispatch it via `EnvelopeDispatcher` on
  `RouterTransport.WEBRTC` when the transport says the session can carry it and the session is open, falling
  back to `RouterTransport.TOR` when that send fails; on Tor otherwise (see [`transport.md`](transport.md)).

Subscribes to `webRtcTransport.outgoingSignals` in its own `runIn(scope)`.

## `DefaultRouter` responsibilities (final)

- implement `Router` lifecycle (`start` / `stop` / `isRunning`)
- take the ambient world (`RoutingContext`) plus routing-owned stores and orchestrator ports, and
  build the kernel and the five services here: the kernel and services reference each other (the
  outbox needs the services' relay copies; the services need the outbox), which one composition
  root resolves with deferred references. Routing is its own composition root below wiring
- build `TorPeerSessions` + `RoutingContext` in wiring, never here — the context is ambient facts (it
  derives `PeerLinks` from its transports)
- own the transport subscriptions (inbound collectors, disposition scope, WebRTC signaler) and
  route tagged outbox outcomes to the owning `OutcomeConsumer`'s mailbox (each declares the tag
  kinds it owns). Every service is a `RouterService` (`runIn`); presence starts before the transports so
  `localTransportStatus` mirrors Tor's bootstrap, the others once the transports are up
- expose the services (`sendMessage` to `OutboundMessenger`, files to `FileService` (which is the `FileCarrier`))
- read the Tor endpoint from `TorTransport.localTorEndpoint`; it caches no copy
- file-transfer sizes arrive as the composition root's `FileLimits` piece (chained from the
  transport limits, guide §2); they are not router config. The small-file gate is the exception in kind:
  `RouterConfig` policy, a network value settled network-wide and receiver-enforced — not a framing size
  (see [`file/design.md`](file/design.md) §15)

## Device roles and audiences (headless relays)

A device of type `HEADLESS` has the role `RELAY` (`DeviceDirectory.getDeviceRole`). The directory's device reads take
an `Audience` and filter in SQL, so every caller says whether relays are included. `MessageCarrier.sendMessage(target, payload, audience)` fans out to the devices the audience includes;
the orchestrator chooses it (`audienceOf`). Always `USERS`: typing indicators, call presence, shown statuses (an
always-on relay would make its owner look online), file seals, space offers and the WebRTC link keeper's targets. The role of the pinged device goes to `FrontierSnapshotProvider`, the requester's to `SyncPayloadProvider`,
so a relay hears of and is served the global chain only. A relay node itself builds `NoWebRtcTransport`: its
reachability reads as no candidate, so its direct path is `UNAVAILABLE` and no session is ever opened
(docs/modules/headless/plan.md §4–5).

## Sprint alignment

| Sprint              | Extension point                                                                |
|---------------------|--------------------------------------------------------------------------------|
| 3 Boot recovery     | `OutboxProcessor.processDue()` on startup; `PacketStoreMaintenance` prunes relay copies over a lowered pledge |
| 5 Files             | `FileInboundHandler` + outbound file enqueue via `OutboundMessenger`           |
| 6 WebRTC resilience | `WebRtcSignaler`, `OutboxProcessor.onWebRtcSessionConnected`          |
| 4 Relay / firewall  | Tor endpoint update stays in Tor ingress wrapper                               |

## Testing strategy

Existing tests remain the safety net:

- `DefaultRouterContractTest` — lifecycle, send, inbound ACK/NACK
- `DefaultRouterOutboxTest` — retry and ACK removal
- `DefaultRouterE2eeIntegrationTest` — end-to-end encrypted delivery
- `DefaultRouterLiveIntegrationTest` — live WebRTC (when enabled)

Focused unit tests for extracted classes can be added where practical (e.g. `EnvelopeDispatcher` with recording
transports, `AckResponder` with a fake dispatcher).
