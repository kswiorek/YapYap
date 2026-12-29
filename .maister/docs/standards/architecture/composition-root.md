## Composition Root

How the core is assembled. This file derives from docs/guide.md §5 (the composition root — the authoritative
rules-of-the-code document), with routing detail from docs/modules/router.md. The built composition roots are
`wiring/DefaultNodeAssembler.kt`, `wiring/VaultGraph.kt` and `wiring/NodeGraph.kt`.

### Two-phase Vault/Node composition, built fresh every start

The composition root (`wiring`) builds the core in two phases, each built fresh on every start. **Vault**
(`VaultGraph`): what exists as soon as the data directory is open, before any local identity — config store, key store,
database, identity store, provisioning, and the Tor backend, which starts connecting while the stores open
(`TorBackend.startAhead`; `Vault.leaveNetwork` ends it when no node follows). **Node** (`NodeGraph`): everything that needs the local identity; its
constructor only wires, and `start()` starts the parts in dependency order.

Source: guide.md §5.

### Orchestrator never constructs; wiring implements its lifecycle ports

The orchestrator never constructs anything. It declares what its lifecycle needs (`NodeAssembler`, `Vault`, `Node` in
orchestrator/boot), and wiring implements those. The public entry point `OrchestratorFactory` lives in wiring; each
platform (JVM, Android, iOS) gives it a `Platform` (keyring, database driver, network monitor, WebRTC engine, logger,
config
watcher). `DefaultOrchestrator` is the lifecycle only: lock, boot diagnosis, setup, start/stop, reset, and the public
state flows.

Source: guide.md §5.

### Components subscribe to their own inputs; wiring has no launch/collect

A component that reacts to another's flow takes that flow (or its owner) in its constructor and collects it in its own
`start()`. The composition root contains no `launch`/`collect`; the only collectors in the lifecycle mirror the node's
flows into the stable public ones.

Source: guide.md §5.

### Constructor injection only — no service locators, no lateinit wiring

Each component takes its dependencies through its constructor as interfaces; no service locators, no `lateinit` wiring
after construction, no DI framework. Something that needs a value only known at runtime (the local device id) is built
after that value is resolved, not patched in later. Construction and assembly happen only in the wiring layer — the only
place `Default*` classes are instantiated (besides tests).

```kotlin
// wiring/NodeGraph.kt — construction happens only here
private val syncCoordinator = DefaultSyncCoordinator(
    pipeline = pipeline, /* … */
    roomChanges = roomEventProjector.stateChanges,
)

override suspend fun start(onProgress: (BootProgress) -> Unit) {
    maintenance.start(scope); router.start(); pipeline.start(scope) // start in dependency order; never launch
}
```

Source: guide.md §5, §9.

### Routing is its own composition root below wiring

`DefaultRouter` composes the kernel and services, but `RoutingContext` and `PeerLinks` are built in wiring, never in
`DefaultRouter` — the context is ambient facts and carries no stores, engines or policies; routing-owned state (routes,
the packet deduplicator, the outbox) and everything routing builds are explicit dependencies of their owners.
File-transfer sizes arrive as the composition root's `FileLimits` piece (chained from the transport limits), not router
config. `DefaultRouter` reads the Tor endpoint from `TorTransport.localTorEndpoint` and caches no copy.

Source: router.md.

### Platform supplies primitives, never components; minimal expect/actual

`Platform` supplies only what really differs per platform, as inputs — `DriverFactory`, `KeyringSessionFactory`,
`AppLogger`, `ConfigFileWatcher`, `FileAccess`, `NetworkMonitor`, the WebRTC engine — implemented per source set as
`Jvm*`/`Java*` classes in jvmMain and `Android*` classes in androidMain. What both JVMs share lives once in
`jvmCommonMain`, named for the technology rather than a platform (`NioFileAccess`, `FileAppLogger`). The common wiring builds every backend from them and picks loopback stand-ins
(`LoopbackTransport` is a run mode, not a platform difference). A choice that needs no runtime input and is never
swapped is an `expect fun` inside its own package (the Tor resource loader); one that needs an input from the app (an
Android `Context`, the keyring namespace) or that tests must replace is a `Platform` member. expect/actual stays
rare: `OrchestratorFactory` (whose common class declares only `create()`, each platform's actual its own
constructor), the `DataDirLock` functions and the Tor resource loader, with actuals in files suffixed `.jvm.kt`,
`.android.kt` and `.ios.kt`.

```kotlin
// wiring/Platform.kt — a platform capability as an internal interface
internal interface Platform {
    val keyringSessionFactory: KeyringSessionFactory
    fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory
    fun logger(logDirectory: Path): AppLogger
    // …
}
```
