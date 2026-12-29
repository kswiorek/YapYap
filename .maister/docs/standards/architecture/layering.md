## Layering

The core is layered like a small network stack: orchestrator → router → transports → protocol, each owning a vocabulary.
This file derives from docs/guide.md §2 (the layer descriptions — the authoritative rules-of-the-code document) and its
§9 checklist, with mechanism detail from docs/modules/router.md and docs/modules/transport.md. A generic three-layer
presentation/business/data split is explicitly rejected: the boundary that matters is who knows about devices and
packets, and who doesn't.

### Layer vocabulary separation

Code belongs to a layer by what vocabulary it speaks. Orchestrator code speaks accounts, rooms and payloads; router code
speaks devices, envelopes, retries and links; transport code only moves bytes. No layer leaks another's vocabulary: the
orchestrator never sees `BinaryEnvelope`, packet ids, link/session state, transport or Tor types; the router never
interprets orchestrator values; transports know nothing about the database, accounts, identity, crypto sessions or retry
policy. Pick the layer by vocabulary first when writing new code.

Source: guide.md §2, §9.

### Orchestrator never addresses devices

The orchestrator models devices only as members of an account (identity facts: keys, type, status, provisional, declared
endpoint). It may name a device as the *subject* of an identity fact using `PeerId`, but never addresses one. The single
exception is bootstrap: before an account exists, an intro or recovery request is sent to a device id plus an
out-of-band `TorEndpoint`.

Source: guide.md §2.

### Router treats payloads as opaque beyond the routing header

The router carries orchestrator values (a typing indicator's room, ping frontiers) but never interprets them: it never
branches on a room, never looks at the DAG or membership, never decides what content to send. When it needs content it
does not own (the frontiers it advertises in a ping), it asks through an interface it declares itself, implemented by
the orchestrator.

Source: guide.md §2.

### Transport types stop at the router

The router folds transport health into its own `LocalTransportStatus` (`Presence.localTransportStatus`); Tor/WebRTC
transport
types never reach the orchestrator, which passes the public `LocalTransportStatus` on as it is. Tor's stall reason
travels
as problem detail, never as headline.

Source: guide.md §2.

### Router is a lifecycle plus one service per concern

`Router` is only a lifecycle (`start`/`stop`/`isRunning`) plus one service per concern, each a narrow interface in
`routing/router`. An orchestrator component takes only the services it uses, never the whole router.

Source: guide.md §2.

### Fan-out split: orchestrator per room, router per account

The orchestrator fans out per room; the router fans out per account (every device of the target account). Whoever
authors a room or global event reads the room's members after the fold commits, so a just-added member is included and a
removed one is not.

Source: guide.md §2.

### Protocol is the bottom of the graph; codecs only encode and decode

The protocol package depends on nothing else in the core. Codecs encode and decode; signing, hashing and encryption
happen elsewhere (room ids are hashed by the DAG's `RoomIds` from bytes protocol defines). The wire format is
hand-written: wire enums carry `wireValue: Byte` constants with a `fromWireValue` companion factory that errors on
unknown bytes; payloads and envelopes encode/decode through `ByteReader`/`ByteWriter` with `require()` bounds checks and
bounded string reads. `kotlinx.serialization` is for config persistence (TOML/JSON config slices, GUI prefs) and, in
`transport/push` only, the JSON of Google's OAuth2 and FCM APIs — never on YapYap's wire.

```kotlin
internal enum class PacketType(val wireValue: Byte) {
    MESSAGE(1), SIGNAL(2), /* … */;
    companion object {
        fun fromWireValue(value: Byte) =
            entries.firstOrNull { it.wireValue == value }
                ?: error("Unsupported packet type value: $value")
    }
}
```

Source: guide.md §2, §9.
