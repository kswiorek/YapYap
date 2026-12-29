## Config and Limits

Where config types live and how size limits are chained. This file derives from docs/guide.md §2 (config service and
Size limits — the authoritative rules-of-the-code document), with the content-lifetime invariants from
docs/modules/envelope-redesign.md §2/§11 and docs/modules/e2ee.md.

### Each layer defines its own config type next to its code

Each layer defines its own config type next to its code (`OrchestratorConfig`, `RouterConfig`, `TorBackendConfig`, …).
The `config` package itself holds only layer-free types: the GUI's setting model (`Setting`, `ConfigValue`,
`UpdateResult`) and the config-file watcher. The aggregate of all layer configs (`RuntimeConfig`), the settings registry
that maps file keys onto it, and loading, watching and distributing config live in the composition root.

Source: guide.md §2.

### Per-device-type defaults are picked at the composition root

A config default that differs by device type (a phone against a desktop or a headless relay) is picked in one place,
`wiring/runtimeDefaultsFor(deviceType)`, which hands `ConfigStore` the defaults the user's settings apply onto. The
field stays one field with one meaning on every device, and the layer reads only its own config: no layer branches on
the platform or on `DeviceType` to choose a config value, and nothing else starts from a bare `RuntimeConfig()` where
the device's defaults apply (the derivation helpers in `wiring/SettingFields` take them as a parameter). Example:
`RouterConfig.relayForOthers` is off for `ANDROID` and `APPLE` and on for `DESKTOP` and `HEADLESS`; `PingProvider`
only reads the flag.

Source: guide.md §2.

### Size limits are chained by the composition root

Each layer states only its own framing overhead (`BinaryEnvelope.maxContentBytes`,
`CryptoLimits.forSessionWireFrameBudget`). The composition root chains the limits from the transport limits
(`wiring/MessageLimits`, `wiring/FileLimits`) and hands each consumer its piece: the router `TransportLimits` and
`FileLimits`, crypto `CryptoLimits`, the orchestrator the max text size. They are constants
(`MessageLimits.FIXED`, `TRANSPORT_LIMITS`, `FILE_LIMITS`), so they are handed over as plain values, not as a
`StateFlow`; only a value that can change while the node runs is a flow in `ConfigStore`.

Source: guide.md §2.

### Content-lifetime config invariants are checked at wiring

Config invariants relating content lifetimes to crypto session retention are enforced by the composition root
(`wiring/ConfigInvariants`): `binaryEnvelopeLifetime < supersededSessionRetention` (relayed messages keep their first
hop's expiry) and, for files, `fileTransferTtl < supersededSessionRetention` — so sealed/ratcheted content stays
openable for as long as any copy can arrive.

Source: envelope-redesign.md §2, §11.

### Four kinds of number: protocol constants, derived sizes, network values, local mechanics

Every number belongs to exactly one kind. (1) **Protocol constants** change only with the format: the block-size rule
and `fileId` version tag, key lengths, decode-time allocation guards, `MIN_FILE_CHUNK_SIZE_BYTES`, the transports'
payload limits (`TOR_MAX_PAYLOAD_BYTES`, `WEBRTC_MAX_PAYLOAD_BYTES`) and the onion port. (2) **Derived sizes** are
chained by the composition root from the transport limits and never configured nor checked after the fact
(`wiring/MessageLimits`, `wiring/FileLimits`: `chunkSizeBytes`, `largeFileFrameBytes`, `maxSealBytes`; fixed, since the
transport limits are constants). (3) **Network values** are layer config fields registered as `FieldSource.NETWORK` in
`wiring/Settings.kt`: everything that shapes how the network performs and may need tuning (lifetimes, cadences, retry
delays, the timeouts that decide a peer is gone, windows between devices), and both sides of any relation between two
devices' values. The network's policy file sets them and then overrides the user; while it leaves one out, a
value written by hand into `userSettings.toml` applies, and the app only shows it (docs/modules/updates.md §1.5, §3). Receivers enforce their own value. Nothing on the policy fetch path
(Tor start-up, SOCKS, probe, supervisor) is a network value. (4) **Local mechanics** — this device's own concurrency,
safety-net polls and pacing — are plain config fields deliberately not in the settings `FIELDS`. Never invent a value
because it sounds right: a bound either derives from something real or is a stated protocol contract.

**An invented value is not a constant.** A `const val` or a literal timeout in the code is right only when a format, an
algorithm or an outside specification fixes the number, or when every device must agree on it. Anything else, however
small, is a field of its layer's config with a comment saying what it does. A GUI concern goes to `UiPreferences`, and
purely visual numbers may stay beside their screens.

Source: owner decision, 2026-12-21; docs/history/file/cleanup.md §2.8.1–§2.8.6.
