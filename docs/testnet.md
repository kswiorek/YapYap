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
has to come from a relay. One group per way Bob leaves, about 9 minutes with all three at the same time.

Every message arrives, in both rooms, for all three ways Bob leaves: Alice closing 0, 3, 15 or 45 seconds after sending,
and 3 seconds after with a relay she only just met (2026-12-24). It guards two faults it found the day before, when up to
four of these five rounds were lost per group:

1. **A dead link looks open.** The message went into it, and relay copies came only after `relayBackupAfter` or a retry.
   Closing before that left no copy anywhere but on Alice's device. A router stop now hands unconfirmed messages to
   relays first, bounded by `closingHandOverBudget`.
2. **A relay just met was not used, and the backup was not repeated.** A new peer had no reliability score until the next
   sweep or start, and the message's one backup was spent on no relay. A new peer now counts as neutral, and a
   backup with no relay to use stays owed.

Closing takes about a second. In two of the fifteen rounds it took about six: WebRTC needed the other five to stop, with
Bob gone without a goodbye.

Also seen while devices join: the first sync of a new device often finds nobody to ask and waits for its backoff, so
onboarding takes about a minute longer than it needs to.

## Planned

The sandbox should cover everything the app does, not only messages:

- **Calls**: starting, answering, ending and losing one, with sound arriving at the other side.
- **Small files**: pushed directly, and through a relay when the recipient is away or the sender closes the app.
- **Big files**: pulled over WebRTC, including a device leaving in the middle and the transfer resuming.

`TestNode` has no commands for calls or files yet; they come first.

## Not covered

Calls and files (planned above), routers and NAT, changing networks, a second relay, TURN, long random runs and Android.
The timing of the real Tor network is not simulated either: circuits here take milliseconds.
