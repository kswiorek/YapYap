# The sandbox: a whole network on one computer

Real nodes in containers on a private Tor network, driven by tests. It is for faults that need several devices, time and
bad luck, so that nobody has to collect logs from other people's devices.

```shell
./gradlew :testnet:test -Ptestnet=true
./gradlew :testnet:test -Ptestnet=true --tests '*BobClosedTest'
```

It needs podman (rootless) and about 7 GB of memory for the five groups that run at once; all of them take about 20
minutes. Without `-Ptestnet=true` the tests are skipped, so a normal build doesn't run them. CI runs `CallTests`,
`VideoCallTests` and `HomeNetworkTests` every night (`nightly-tests.yml`); run the rest by hand before a release. The first run
downloads base images. After that the containers have no way out of the computer: nothing touches the real Tor network,
a
real YapYap network or `~/.yapyap`.

## What runs

- **Tor** (`containers/tor-network`): one container with three directory authorities and five relays. Now and then a
  new one is slow to publish its first address: when the first desktop is not online within 5 minutes, both start again,
  once, and the first start's log goes to `<label>-first-start`.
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

**Screens:** every desktop has a virtual screen of 1280 by 720 (Xvfb), captured as any desktop's (`MovingScreen.kt`). `share`
puts squares on it that change 30 times a second: a few, which arrive in the size and frame rate asked for, or many
(`wild`), which take all the data a video may have. `picture` says how high somebody's screen arrives and how many frames a
second, and `traffic` how much a device receives and sends over all its connections. Video is encoded in software, and there
are no cameras: a container has none.

**An older version:** `-PolderVersion=v0.4.2-beta2`, a tag of this repository, also builds a desktop with that version's core
(`Sandbox.desktop(older = true)`), which `Sandbox.update` later brings to today's version with its data kept. It is built from the tag's own testnet with today's video commands; what those lack in the
older core is in `testnet/older`. Versions up to v0.4.4-beta2 can't join a network of a newer one or let it in: their
intro has no genesis ([`global events.md`](global%20events.md) §3). Both groups below need a later tag as the older one.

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

Devices that join used to take about a minute longer than needed: what the sponsor's first messages left missing waited for
the sync grace, which is for messages that are still being pushed. A newcomer now asks at once (2026-12-28).

### The first link after a start (`FirstLinkTests`)

Alice's address is never published after her start, so nobody can reach her and everything goes over links she opened. She
writes the moment her app stops saying that it is connecting: both chats and the group have it, what was written to her
meanwhile arrives, and Carol, who is away then, gets it after she is back.

### A long history (`LongHistoryTests`)

Alice adds a second desktop to an account whose room has 130 messages, three pages of a sync. It guards a fault that made
every page wait a minute (2026-12-28).

### Pushes and receiving (`PushTests`)

Bob has a desktop and a sleeping phone, Alice a desktop, and each has a relay that pushes. About 10 minutes.

- The desktop is off, its user is away, leaves a message unread, or it froze: the phone is woken and has the message.
- The user is at the desktop: the phone is left alone.
- Alice closes right after sending: the phone is woken and gets the message from a relay.
- One of the two providers hangs: the other one pushes. With none reachable Alice is told, and the push is made up for.
- A call wakes the phone at once, and it rings while the call still does.
- What was read on the desktop is not unread on the phone later, and a backlog arrives complete.
- The same through UnifiedPush.

It guards two faults, both only when Alice closes at once and depending on timing: the wake was held back for a desktop
whose link only looked open, and it was dropped for a phone that had said goodbye while a link to it still looked open.

### Shown status (`ShownStatusTests`)

Bob has a desktop he uses and a second device nobody does. Alice sees him online, away or offline by how he uses the
desktop and by what he chose on the other device, and offline while only that one runs, although it gets her messages. The
other device shows Bob himself the same.

### Calls (`CallTests`)

Direct and group calls between three desktops: ringing, declining, ringing out, sound both ways, mute, an app that
crashes and comes back, and a short interruption. About 5 minutes.

### Shared screens (`VideoCallTests`)

Alice shares her screen with Bob and Carol, and everybody limits what they take or send (docs/modules/av/design.md §9.4). About 12
minutes.

- A viewer with a limit gets a smaller picture and the others keep theirs, also when the limit changes while it is shown.
- A viewer's data limit holds for all they watch together, and a sender's is split between the viewers.
- The limit is kept after the screen is shared again, a crash on either side and a short interruption.
- Three people who are all muted cost each other about 15 kbit/s, where talking costs 146 (2026-12-28; Tor and the
  connections' own checks included).
- A voice limit set in the call by one person saves data both ways, and everybody is still heard.
- A shared screen that stands still for half a minute costs almost nothing, somebody who starts to watch it then sees it,
  and it goes on at full size when it moves again.

### An older version in the call (`OlderVersionTests`)

Bob's desktop runs an older version: calls ring and carry sound, he gets the full picture of a shared screen while Carol's
limit holds, and his own screen arrives at both. Skipped without `-PolderVersion`. kswiorek/YapYap#75 removes it.

### Rooms with an older version (`OlderRoomTests`)

Half of the devices run a version from before the self room, `-PolderVersion=v0.4.1`; skipped without it.

- Direct chats started by the newer side, by the older one, and by both while neither reaches the other show the same at
  both, and so does a room the older one makes.
- One account has a desktop of each version. The newer one writes settings and a note, which the older knows nothing of:
  it goes on with everything else, also after a restart. Once updated in place it has them too, and writes notes itself.

### Homes and changing networks (`HomeNetworkTests`)

Alice and Bob are each behind a router. Calls connect directly through ordinary routers and need the TURN server between
symmetric ones, a call and a limited picture go on after one side changes networks, and messages of both sides arrive after one was
offline. About 10 minutes.

### Devices added apart (`NewDevicesTests`)

Alice's desktop is off while Bob's first desktop adds a second, and that one a third. Then the first goes off, the only
one of Bob's desktops that Alice knows, and Alice comes back and adds a second desktop. About 8 minutes, both at the same
time:

- With three relays (two of Alice's, one of Bob's) everyone knows every device although Bob's first desktop stays off,
  and Alice's new desktop can write to Bob's third.
- Without relays nobody who is on can introduce the two sides, so Alice's desktops don't learn of Bob's new ones. They do
  once his first desktop is back: Alice's first within seconds, her second a minute later (2026-12-24).

### The self room (`SelfRoomTests`)

Alice archives a room, mutes another and writes a note to herself while her second desktop is off. It has all of it once it
is back, and so has a third desktop, which the second adds while the first is off. Bringing the room back on
the third brings it back on the second. About 3 minutes.

### Sleeping and waking up (`WakeTests`)

Alice's computer sleeps for 45 seconds with the app open. Her network works again as she wakes up, 25 or 75 seconds later;
until then her router drops everything while she counts as connected. What she writes then arrives within
30 seconds of her network's return. About 12 minutes, the three groups at the same time.

It guards four faults (2026-12-25), which cost 14 to 70 seconds: the first dial met Tor's closed SOCKS listener
and was charged a backoff on every wake; peers sat out that backoff although Tor worked again; Tor was refreshed only
once, before the network carried anything; and then with growing pauses, so a network that came back just after a refresh
waited for the next.

### Small files (`SmallFileTests`)

Files that are pushed, 9 MB each. Bob is away and Alice closes the app 45 seconds after sending: he gets the file from
the relay, also when that died while it took the file. Bob's or Alice's app dies 0, 1 or 4 seconds after the send. Bob
adds a desktop while Alice is away, and it gets an older file from his first one. Every file is compared by its checksum.

### Big files (`BigFileTests`, `PullInterruptedTests`)

Files that are pulled over WebRTC, 150 MB and 1 GB, with Alice and Bob each behind a router.

- A file above the automatic limit waits for the user.
- A pull goes on where it stopped after either side crashed, closed the app, slept or changed networks, and after its
  router carried nothing for a minute. The two sides run at the same time.
- With Alice away, or both behind symmetric routers without a TURN server, the pull waits and starts once it can.
- A disk without room for the file is said, and the download can be asked for again. When the disk fills to the last byte
  during the pull, the app goes on once there is room.

### The soak (`FileSoakTest`)

```shell
./gradlew :testnet:test -Ptestnet=true --tests '*FileSoakTest' -PsoakMinutes=480
```

Files of up to 4 GB from random devices to four desktops, while devices crash, close, sleep or lose their network. It is
skipped without `-PsoakMinutes`. After each round everyone comes back, and each device has to get the file with the bytes
that were sent; one that does not is noted, and the run goes on. The test lists all of them at the end and fails.
Every 90 minutes it starts over with a new network and the next seed, whose logs are in `soak-<session>-seed-<seed>`.
`-PsoakSeed` repeats a run's choices, not its timing. The computer must not go to sleep meanwhile: put
`systemd-inhibit --what=idle:sleep:handle-lid-switch` before the command.

### Seen on the way

- Every call over the TURN server lost its connection a second after it had one, and got it back about every 12 seconds. It
  was the sandbox: coturn closes a relay when a packet to it cannot be sent, and the sandbox had no way to the addresses that
  devices have at home. The server now sends those to nobody, as they get lost on the internet (2026-12-28).
- A message that another desktop held for Bob could wait after he was back (65 to 90 seconds, in about every second run
  of `BobFrozenTest`), for two reasons, both fixed. His new link replaced the holder's old, dead one while that still
  looked open, and nobody was told that he returned. And his WebRTC offer to the holder waited behind one to Alice, who
  was gone, so the holder kept sending over the dead direct link. Since then all came within 12 seconds of his return
  in 25 rounds (2026-12-24).
- Messages of one second are shown in the order of their random ids, on every device and also the sender's: a page is
  sorted by `created_at_epoch_seconds, message_id`.
- With echo cancellation switched off, a microphone that hears the very tone the speaker plays still arrives almost
  silent. With different tones it does not. Not looked into further: it may be the native library.

## Planned

- One Android emulator.

## Not covered

Android: that Google Play services deliver a push, that Android starts the app for it, and its
notifications. This needs a phone or an emulator with Google Play and a real Firebase project
(`docs/modules/mobile/push-notifications.md`, "Firebase setup"). The timing of the real Tor network is not simulated either:
circuits here take milliseconds.
