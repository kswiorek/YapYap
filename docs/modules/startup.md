# Starting up

What a start does, in which order, and how long it takes. Three starts matter: a push wake until the first Tor link, the
Android launcher until the room list, and the desktop until the room list.

## Order

`DefaultOrchestrator.start()`:

1. Data directory, logger, data directory lock.
2. The vault: config, then two things at once.
   - Tor's daemon starts, adds our onion and connects (`TorBackend.startAhead`). It needs only the config and its own
     files. A device without an onion key skips this: it has never run a node.
   - The keyring, the encrypted database and boot diagnosis.
3. The node is built and started. `router.start()` waits for what is left of Tor's launch: the SOCKS listener and the onion,
   not the bootstrap.
4. `Running`. The GUI then shows the room list; the folds, sync and links go on behind it.
5. At Tor 100% the link keeper dials every peer, those seen last first: only `torLinkMaxConcurrentOpens` are dialed at
   once, and an offline one can hold its place for up to `sessionDialBudget`. A push doesn't say who sent it, so the peers
   seen last are the best guess.

A start that ends without a node (setup, reset, a failure) stops Tor again (`Vault.leaveNetwork`).

## Measuring

Every start logs its phases at INFO as `BOOT_PHASE`: "Node starting", "Launching the Tor daemon", "Tor daemon launched",
"Tor SOCKS listener open", "Vault open", "Node running". `TOR_HEALTH_CHANGED` and "Tor session connected" give the rest. Compare
release builds only, and measure both versions one after the other: the times after Tor 100% depend on the network that
hour.

## Times

About what a start takes, in medians on an x86_64 emulator and a Linux desktop with release builds (December 2026; the tables are in
[`docs/history/startup-times.md`](../history/startup-times.md)): a push wake has its first Tor link after 3.9 s, the Android
launcher shows the room list after 1 s, the desktop after 1.9 s. Starting Tor ahead of the vault and dialing the peers seen last
first saved 0.4 to 0.7 s of each.

A phone is much slower: one start of an older build on a Xiaomi took 2.4 s to open the database and then 5.0 s to launch Tor's
daemon, one after the other. Overlapping the two should save about 2 s there; it has not been measured.

## Looked at and left

- **A baseline profile**: with the whole app compiled ahead of time the room list came no sooner than with nothing compiled
  (0.99 against 0.95). A slow phone may differ.
- **Tor's daemon launch** (about 0.65 s): mostly kmp-tor polling for Tor's control port.
- **SQLCipher's key derivation**: the master key is given as a passphrase, so every open derives the real key from it again.
  It is part of the 0.3 s that opening takes on the emulator; how much was not measured. Keeping the derived key in the keyring would
  avoid it, at the price of one more stored secret.
- **`Running` before Tor's daemon is up**: the room list needs only the database. On the emulator there is about 0.2 s left to
  gain; on a phone whose Tor takes 5 s to launch, more.
