# The sandbox: a whole network on one computer

Real nodes in containers on a private Tor network, driven by tests. It is for faults that need several devices, time and
bad luck, so that nobody has to collect logs from other people's devices.

```shell
./gradlew :testnet:test -Ptestnet=true
./gradlew :testnet:test -Ptestnet=true --tests '*BobClosedTest'
```

It needs podman (rootless) and about 6 GB of memory for all groups at once. Without `-Ptestnet=true` the tests are
skipped, so neither a normal build nor CI runs them. The first run downloads base images. After that the containers
have no way out of the computer: nothing touches the real Tor network, a real YapYap network or `~/.yapyap`.

## What runs

- **Tor** (`containers/tor-network`): one container with three directory authorities and five relays.
- **Desktops** (`TestNode.kt`): the core as the desktop app builds it (`NodeMode.FULL_CLIENT`), with HTTP commands on the
  container's loopback in place of the GUI. A normal stop waits for the node as long as closing the app's window does
  (20 seconds, `SHUTDOWN_TIMEOUT` in composeApp's `main.kt`).
- **Relay**: the relay's released image (`headless/packaging/Containerfile`), driven by its own command line.

The core and the relay are not changed for it. Their Tor library unpacks a Tor program from a jar; the images hold that
jar with a script in the program's place (`containers/testnet-tor`), which starts the same Tor with the private network's
settings. They have to be on Tor's command line: the core reloads the configuration while Tor runs, and settings from a
file are lost then. The core's WebRTC needs a sound server to start, so the desktop image runs one that plays into nothing.

## Writing a scenario

`Sandbox` starts a network and adds devices; `Desktop` and `Relay` are the devices. A device can `close()` (as its user
does), `crash()` (the process dies, the system closes its connections), or `freeze()` (silent with its connections open,
as after closing a lid) and `restartFrozen()`. A test class owns its sandbox, so classes run at the same time.

Every run leaves its logs in `testnet/build/testnet-logs/<label>/`: one file per device, and `timeline.log` with all of
them in order and the scenario's own steps marked `=====`.

## Scenarios

### Sending, then closing the app (`SendThenCloseTests`)

Alice writes to Bob, who has just left, and closes the app soon after. Bob comes back while Alice is away; the message
has to come from a relay. One group per way Bob leaves, about 11 minutes with all three at the same time.

**These tests fail today: they show an open fault.** Results of 2026-12-23, for the room only Alice and Bob share:

| Alice closes after | Bob closed the app | Bob's app crashed | Bob's device froze |
|--------------------|--------------------|-------------------|--------------------|
| 0 s                | lost               | lost              | lost               |
| 3 s                | delivered          | lost              | lost               |
| 15 s               | delivered          | delivered         | lost               |
| 45 s               | delivered          | delivered         | delivered          |
| 3 s, relay just met | lost              | lost              | lost               |

"Lost" means missing for a minute while Alice was away; every such message arrived once she was back. In the group room
Carol, who is online, sometimes brings it instead.

Two causes show in the logs:

1. **A dead link looks open.** Alice's message goes into it, and relay copies are made only after `relayBackupAfter`
   (30 s) without an ACK, or at a retry (10 s over WebRTC, 60 s over Tor). `DefaultRouter.stop()` does not look at
   messages nobody has confirmed, so closing before that leaves no copy anywhere but on Alice's device. For a few seconds
   this also happens after Bob closed properly.
2. **A relay just met is not used, and the backup is not repeated.** A new peer has no reliability score until the next
   sweep (`sweepInterval`, 15 minutes) or start of the app, so `selectRelays` returns none.
   `OutboxProcessor.backUpToRelays` has claimed the message's one backup by then, and it is never made later.

Also seen while devices join: the first sync of a new device often finds nobody to ask and waits for its backoff, so
onboarding takes about a minute longer than it needs to.

## Not covered

Routers and NAT, changing networks, a second relay, TURN, long random runs and Android. The timing of the real Tor
network is not simulated either: circuits here take milliseconds.
