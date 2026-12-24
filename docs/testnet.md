# The sandbox: a whole network on one computer

Real nodes in containers on a private Tor network, driven by tests. It is for faults that need several devices, time and
bad luck, so that nobody has to collect logs from other people's devices.

```shell
./gradlew :testnet:test -Ptestnet=true
./gradlew :testnet:test -Ptestnet=true --tests '*BobClosedTest'
```

It needs podman (rootless) and about 6 GB of memory for the three groups that run at once; all of them take about 23
minutes. Without `-Ptestnet=true` the tests are skipped, so neither a normal build nor CI runs them. The first run
downloads base images. After that the containers have no way out of the computer: nothing touches the real Tor network,
a
real YapYap network or `~/.yapyap`.

## What runs

- **Tor** (`containers/tor-network`): one container with three directory authorities and five relays.
- **Desktops** (`TestNode.kt`): the core as the desktop app builds it (`NodeMode.FULL_CLIENT`), with HTTP commands on the
  container's loopback in place of the GUI. A normal stop waits for the node as long as closing the app's window does
  (20 seconds, `SHUTDOWN_TIMEOUT` in composeApp's `main.kt`).
- **Relay**: the relay's released image (`headless/packaging/Containerfile`), driven by its own command line.

The core and the relay are not changed for it. Their Tor library unpacks a Tor program from a jar; the images hold that
jar with a script in the program's place (`containers/testnet-tor`), which starts the same Tor with the private network's
settings. They have to be on Tor's command line: the core reloads the configuration while Tor runs, and settings from a
file are lost then.

What a scenario can add (`Sandbox`):

- **A second device** of an account. It is a desktop to the core, but one with a push target can stand in for a phone:
  closed is Android having stopped the app, and the test starts it when its push arrives.
- **Push services** (`PushServer.kt`): one server under the names of Google's FCM and of a UnifiedPush server, with a
  certificate the images trust (made when they are built, for the sandbox only). It counts the pushes per target. The
  Firebase project and its key are made up (`FirebaseProject.kt`): no account at Google is needed.
- **Homes** (`containers/home-router`): a network whose only way out is a router, an ordinary or a symmetric one. A
  device can move between networks while it runs.
- **STUN and TURN** (`containers/stun-turn`): coturn, STUN under the names of the core's default servers.

The network's addresses are of the public internet (44.x), since the core pushes to no private ones. The network has no
way out, so nobody's are reached.

**Sound:** every desktop's microphone hears a steady tone at a pitch of its own, and its speaker plays into nothing. The
`call` command turns noise suppression and voice detection off, which would remove a tone. How loud a device arrives at
the others says whether the call carries sound. It stays as last measured when a connection is lost, so after an
interruption use `awaitSoundBothWays`.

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

### Pushes and receiving (`PushTests`)

Bob has a desktop and a sleeping phone, Alice a desktop, and each has a relay that pushes. About 10 minutes.

- The desktop is off, its user is away, leaves a message unread, or it froze: the phone is woken and has the message.
- The user is at the desktop: the phone is left alone.
- Alice closes right after sending: the phone is woken and gets the message from a relay.
- One of the two providers hangs: the other one pushes. With none reachable Alice is told, and the push is made up for.
- A call wakes the phone at once, and it rings while the call still does.
- What was read on the desktop is not unread on the phone later, and a backlog arrives complete.
- The same through UnifiedPush.

**Open fault:** the wake is lost when Alice closes while her link to Bob's desktop still looks open, although the
desktop
is gone. `DefaultPushWakes` gives a linked desktop `pushDesktopAckWait` (10 s) to confirm first, and `awaitAsked` does
not look at the messages in that wait when the router stops. The message itself is at the relays. The two
`…senderClosesAtOnce…` tests fail when it happens, which depends on timing.

### Calls (`CallTests`)

Direct and group calls between three desktops: ringing, declining, ringing out, sound both ways, mute, an app that
crashes and comes back, and a short interruption. About 5 minutes.

### Homes and changing networks (`HomeNetworkTests`)

Alice and Bob are each behind a router. Calls connect directly through ordinary routers and need the TURN server between
symmetric ones, a call goes on after one side changes networks, and messages of both sides arrive after one was
offline. About 10 minutes.

### Seen on the way

- Messages of one second are shown in the order of their random ids, on every device and also the sender's: a page is
  sorted by `created_at_epoch_seconds, message_id`.
- With echo cancellation switched off, a microphone that hears the very tone the speaker plays still arrives almost
  silent. With different tones it does not. Not looked into further: it may be the native library.

## Planned

- **Small files**: pushed directly, and through a relay when the recipient is away or the sender closes the app.
- **Big files**: pulled over WebRTC, including a device leaving in the middle and the transfer resuming.
- Long random runs, and one Android emulator.

`TestNode` has no commands for files yet; they come first.

## Not covered

Files (planned above) and Android: that Google Play services deliver a push, that Android starts the app for it, and its
notifications. This needs a phone or an emulator with Google Play and a real Firebase project
(`docs/mobile/push-notifications.md`, "Firebase setup"). The timing of the real Tor network is not simulated either:
circuits here take milliseconds.
