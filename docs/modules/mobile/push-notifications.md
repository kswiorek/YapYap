# Push notifications and process management

**Status: redesigned 2026-12-21; built up to what waits for the owner's tests
([Build order](#build-order), phase 6).** Push was first built in Phases
P0–P9 (December 2026). A review found gaps in it, and this document replaces that plan with the design agreed with the
owner. [What the redesign started from](#what-the-redesign-started-from) lists what existed. Item 1 of [`plan.md`](plan.md).

Comments in the code that cite "P1"–"P9", "Settled Decision n" or a "P<n> Status" mean the previous version of this
file, at commit `ad67682a`. Each phase below rewrites the comments of the code it touches.

Session-start prompt (paste with `N` filled in):

> Work on Phase N of `docs/modules/mobile/push-notifications.md`. Read the whole document first, then `.maister/docs/INDEX.md`
> and the standards the phase names. Don't reopen decisions marked Owner or Agreed. Update this document when done.

**How to read it:** [Decisions](#decisions) says what was decided, by whom and why. Sections 1–7 are the design, and
[Build order](#build-order) says how to build it.

## Goals

1. Nothing keeps the app running in the background. A phone sleeps until something wakes it.
2. A wake is tried until the phone shows up or there is no point any more, not sent once and hoped for.
3. You are alerted on the device you are using, and your phone takes over when you leave your PC.
4. The push service (Google, or a UnifiedPush server) learns as little as possible.
5. Only a volunteer who runs a push provider sets up Firebase. Everyone else installs the app and allows notifications.
6. Push uses the paths the core already has. It adds no queue, retry loop or score of its own.

Push stays a latency optimization (`docs/guide.md` §6). A lost wake never loses a message: the phone gets it at its next
periodic sync or when the app opens.

## Vocabulary

- **Provider:** a device that sends pushes for others. The code calls it a push gateway.
- **Wake:** the empty push that makes a phone start and sync. It never says what is new.
- **Phone:** any device with a push target, tablets included.
- **Desktop:** a device of type `DESKTOP`. A `HEADLESS` device is never counted as one: it cannot know whether its
  owner has seen anything.
- **Handover:** a desktop waking its own account's phones because its user is not there.

## Overview

| Situation                                           | What happens                                                                          |
|-----------------------------------------------------|---------------------------------------------------------------------------------------|
| None of the person's desktops can be reached        | The sender wakes the phone at once                                                    |
| A desktop confirmed the message, and they are at it | Only the desktop alerts                                                               |
| A desktop confirmed the message, and they are away  | The desktop wakes the phone                                                           |
| They leave with unread messages                     | The desktop wakes the phone then                                                      |
| A linked desktop does not confirm in time           | The sender wakes the phone                                                            |
| A call                                              | Every device rings at once; the sender wakes the phones without waiting for a desktop |

The sender cannot tell "there" from "away": the desktop's ACK is the same.

---

## Background for a reader without context

YapYap is a messenger for 20–40 people who know each other. There is no server: every device runs the same Kotlin core
and talks to the others over Tor, sometimes over WebRTC. What this document relies on:

| Term                   | Meaning                                                                                                                                       |
|------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------|
| **Account, device**    | A person has one account and several devices: phones, PCs, perhaps a headless relay. Messages are encrypted per device                        |
| **Link**               | An open Tor or WebRTC session to a device. It can look open for up to 2 minutes after the other side died                                     |
| **Outbox**             | The sender's stored queue, one row per message and target device, kept until an ACK, a final NACK or expiry (2 days)                          |
| **ACK / NACK**         | The receiver's signed answer. ACK means processed, not merely received                                                                        |
| **Relay copy**         | When a device can't be reached or doesn't ACK, the outbox leaves encrypted copies with other members' devices                                 |
| **DAG, tip, frontier** | Each room's history is a graph in which a message names the ones before it. Tips have nothing after them, and the frontier is the set of tips |
| **Ping, sync**         | Devices advertise frontiers in pings. One that sees an unknown tip asks for what is missing. This pull path guarantees delivery               |
| **Candidate loop**     | `CandidateRequestCore`: picks a linked device that may have something, asks it, and tries the next if it refuses or stays silent              |
| **SYSTEM packet**      | Small, signed, not end-to-end encrypted, normally not stored: ping, typing, call presence, ACK                                                |
| **MESSAGE envelope**   | End-to-end encrypted content that goes through the outbox and relays                                                                          |
| **Global chain**       | The signed log every member has: accounts, devices, the services devices offer, push targets                                                  |

The code's layers keep their own vocabulary (`docs/guide.md` §2). The **orchestrator** knows accounts, rooms and
content. The **router** knows devices and envelopes and never looks at content. The **GUI** decides what the user sees.
Tests enforce this.

---

## Decisions

Quotes are the owner's own words from the design conversation of 2026-12-21, unedited, typos included; "…" marks a cut.
Where a short answer means little alone, the question it answered is given.

- **Owner:** the owner said it.
- **Agreed:** proposed by the assistant and accepted by the owner, directly or in the final round ("It does make sense,
  ok, so are there any open questions left for the design?" and "Let's agree on those and then you can write it").
- **Details U1–U11:** added while writing and settled with the owner afterwards.
  The [list below](#details-settled-later)
  holds them; treat them as Agreed.

**Do not reopen an Owner or Agreed decision while implementing.** If the code makes one impossible, stop and ask.

### The original idea

> "A peer that sends a message to a device that is marked as android on the peer table … if it has no link to the target
> peer, it sends a system envelope to a push provider with the highest reliability (and has a link with) that requests
> it sends a push with some encrypted data to the peer"

> "either the push has actually the content of the message or it just tells the app to wake up and download the message
> the normal path … the app shows the actual content in a notification to the user and closes the process. This also
> needs to work in a similar way for calls."

> "The important part here is proper process management, nothing should require the app to run constantly in the
> background and notifications should be reliably sent while revealing as little metadata as possible to the push
> provider."

The review compared the P0–P9 build with this. Delivery matched. Choosing the most reliable linked provider, retrying,
and closing as soon as the work is done did not.

### Principles

**D1. Reuse the core's paths.** *Owner.*

> "The important part is that the code actually uses the existing paths in the code not invents a whole bunch of things
> glued on top that is just for the push, it can work a little bit differently"

Before adding a queue, timer, table, packet or score, look for the mechanism that exists. Each new wire type below says
why no existing one fits.

**D2. Only the volunteer who runs a provider does any setup.** *Owner.*

> "I don't want to ask people "here is the nice app I made, but do give me all your details and add your phone there" it
> is not a great setup. … My dream is that only the one creating the push provider has to do the google setup (and that
> is voluntary), for everyone else it just works."

> "Ok, so the most important part is that the technically difficult part - setting up the firebase project stays for
> volunteers who set up their push providers, right? The users do not have to care about the details?"

Everyone else sees Android's "allow notifications?" prompt, and a phone without Google services also needs a
UnifiedPush app. No screen may ask an ordinary user for a key, a project, an account or a provider. The phone's
provider picker is optional and starts on automatic.

**D3. Do our best to wake the phone.** *Owner.*

> "I think we should do our best to either send a push notification or wait until the phone comes online, perhaps it
> should not be that urgent for messages, but for calls definitely."

Hence separate timings for messages and calls (§1.3).

### Sending

**D4. Wakes run on the sync retry loop.** *Owner.*

> "I think we can reuse a part of the sync retry loop here, it should be a similar mechanism, just with a different
> policy here, what do you think? We try the next available push provider that we have a link to"

> "How do we do that so that it does not create a whole mess? Maybe make the retry loop even more universal with
> candidates of some type?"

Answer agreed: candidates need no types, because every candidate is already a device. Only the account lookup and the
fixed backoff have to leave the loop. *Rejected:* a separate dispatcher with its own queue and window (the P4 design; it
never retried), and generic candidate
types.

**D5. Use the reliability score, and only providers with a link.** *Owner.*

> "we do need to change the logic about the provider's reliability, it is reported so we may as well use it, if we don't
> have a link with them there is no point to send to them, so that check can also be there"

**D6. The triggers are those of the relay copies.** *Owner.*

> "We do need a wake on the same trigger as the relays here"

*Rejected:* checking for a link once, at send time. A dead link then suppressed the wake for up to 2 minutes.

**D7. A provider is judged by whether the phone shows up.** *Owner.* The owner raised that a genuine provider may not
work, and that reliability doesn't measure it:

> "there can be quite a few steps in there that may mean even with someone who genuinely sets up a provider, a provider
> may not work at all, and the reliability does not measure that at all. … We cannot send the push notifications as
> cheaply as pings test the reliability and get another score value"

Three checks were proposed: a provider's self-test, a daily test by each phone, and judging every real wake by whether
the phone connects. The answer:

> "the third one is good enough, I don't think it makes sense to do the test once per day and keep all the states there"

*Rejected:* test pushes, stored test results, a second score. *Kept (Agreed):* one validate-only send when the volunteer
saves the setup, since otherwise nobody tells them the key is wrong.

*Exception (Owner, 2026-12-25):* a target that only alerts its user (§2.2), since it would go on alerting otherwise. The phone shows up when its user opens the
app, so an accepted push ends the wake, and the provider is not judged by it.

**D8. Only text messages and ringing calls wake a phone.** *Owner.* Asked "Should friend requests and space invitations
wake the phone?":

> "No, that should remain once the app opens"

**D9. Tell the user when nobody can be notified.** *Owner* for the idea, *Agreed* for the form.

> "perhaps give a return to the gui if there are none available so the user knows the notification cannot be sent if
> that
> does not make too much of a mess in the code structure."

Agreed form ("Yes, I agree with the design"): a live status rather than a send result, because a provider may link
seconds later; a quiet line in DMs only, which clears itself. *Rejected:* an error on send, and group rooms.

### Providers

**D10. Anyone can run a provider, with the same project or another.** *Owner.*

> "Here the idea was that the device does not really care what key it gets."

> "in theory everyone should be able to set up their push provider, would individual users have to do anything to
> register with both? The push providers on the network can be as many as devices, having the same key, or each one
> having different."

What Google allows, and so what was agreed: a phone registers with one project, but another project's key may send to it
once that project's owner approves its service-account email. The phone therefore publishes its **project**, never a
provider. Users register with nobody by hand. Providers of different projects without that approval cannot replace each
other, so setup offers to join an existing project first. *Rejected:* registering a phone with several projects.
Firebase does not support it, and it was checked in the library.

**D11. UnifiedPush uses the same mechanism.** *Owner.*

> "About the UnifiedPush, that is meant as a fallback, could that work in the same way as the push providers? Also to
> reuse the same mechanism."

Asked whether desktops and relays should send UnifiedPush wakes by default, with a switch to turn it off:

> "Yes, we can do that with the optional toggle"

*Rejected:* the sender posting straight to the endpoint, which showed its IP address to the push server.

**D12. VAPID is removed.** *Owner:* "But ok, we can drop the VAPID". It ties an endpoint to one sender key, so providers
could not replace each other. Without it, someone who learns an endpoint could send junk that briefly wakes the app; the
endpoint is published only inside the network, and the phone ignores what is not encrypted to it.

**D13. No setup file.** *Owner.*

> "About the setup file, I think we can remove that completely, the gui gets the settings, the headless relay will get
> its toml config as usual"

*Changed 2026-12-23:* that removed the import file, which was read once and moved into the keyring. The setup now lives in
`services.toml`, which stays and is the only place it is kept, on a desktop too (§2.4).

### The phone

**D14. A wake shows no "running in the background" notification.** *Owner.*

> "I don't like the "running in background" notifications, is it possible to remove them completely?"

Android ties that notification to foreground services, so wakes stop using one and run as an expedited job.
Notifications
remain for calls in progress and the always-on mode. Asked about the job design, whose main risk is that Android delays
jobs started by UnifiedPush:

> "Yes, if unified push doesn't work we can make some other mode that adapts to it, for now let's do that for firebase."

So both paths use the job, Firebase is the one that has to work, and UnifiedPush gets its own mode only if real phones
show it needs one. Don't build that mode in advance.

*Changed 2026-12-25:* a wake runs the node service again, as well as the job. On the owner's Xiaomi, HyperOS froze the
app about 5 seconds after the push while the job ran, usually before Tor had connected, and messages came one to two
minutes late. The owner agreed to the service and its notification ("Checking for messages"). Android may hold that
back for 10 seconds, so a short wake may show none. It also ends as soon as the messages are in, while the job goes on
until the node is idle: the owner found the notification up for too long. It has a group of its own, since HyperOS
otherwise stacks it with the message that came, and one line with no arrow to expand it (`notification_line.xml`; very
large text brings the arrow back). Two wakes with the battery saver at its default,
one after 10 idle minutes, were not frozen, but the phone froze no other app at that time either, so it is to be tried
again with the phone unplugged.

**D15. A 30-second timer decides when the phone stops.** *Owner.*

> "we should optimize it so that it has a timer of some 30s that gets reset on each new message (or meaningful packet)
> and if it gets nothing new before it expires, it shuts down."

*Agreed additions:* it starts at the first link, because Tor may use up 30 seconds by itself; a ringing call, a running
sync or an owed wake holds it; it gives up after 3 minutes; it replaces the periodic sync's fixed window and the linger.

**D16. No special care for old Android versions.** *Owner.* Asked whether a brief notification on Android 9 to 11 is
acceptable:

> "Yes, I don't think anyone will use the older androids, the earliest one that is expected is 13"

**D17. Both process bugs are fixed.** *Owner.* On the missing wake lock: "That should be fixed, definitely, perhaps
optimized as I mentioned". On the swallowed call wake: "We do need to address that as well".

### Away and read state

**D18. The problem.** *Owner.* This is the "difficult part" of the design; test every away change against it.

> "discord, for example does not send a phone notification when the pc app is online, but then I start my pc, discord
> auto starts, I leave for work and I sometimes get the notification if discord correctly detects that I am away from
> the pc or sometimes it just sends the notification to the pc and the phone gets nothing, on the other hand if the
> phone gets pushes all the time it would be annoying while in a game or something when I do have the app open and I am
> clearly using the PC."

> "The simple way would be to detect links, but that does not solve having the app open while away from the pc, so we
> would need to detect and transmit the "away" state somehow, possibly with pings and then also the edge case if the app
> has an unread notifications and the pc turns to "away", it should send a push to the phone to wake it up and pick up
> the messages."

**D19. Your own devices handle your pushes.** *Owner.*

> "If any of the account's devices is online (not counting relays), the push is skipped ant the account's devices handle
> the pushes. Does that make sense?"

*Agreed refinements:* "online" means a desktop **ACKed** the message, since a link can look open after the PC died; and
only desktops count, since a tablet awake for 30 seconds must not take responsibility for the phone. *Rejected:* telling
friends whether you are away. They would learn when you are at your PC, and pings are 5 minutes
apart. (*Replaced* 2026-12-29: friends do see it, by a packet of its own; [`shown-status.md`](../shown-status.md) §8.) *Exception (Agreed):* calls ring everywhere at once, because waiting uses up the ring.

**D20. Own devices do tell each other about activity and reading.** *Agreed.* The owner asked whether it could be
avoided:

> "In this case perhaps we do not even need the packet, if the pc is the last online device, it sends the push, would
> that work, or does it have any edge cases?"

It was kept for three cases: the phone's periodic sync would alert again for messages read on the PC; with two PCs, both
or neither would wake the phone; and the phone would alert for messages the PC is already showing.

**D21. Losing power is an accepted gap.** *Owner.*

> "I guess the sudden power loss would be accepted, the user is most often there when shutting down, so you would see
> that you have messages there before you close."

**D22. "New" means not seen on any of your devices.** *Owner* for the question, *Agreed* for the answer.

> "The push does not notify the phone about any particular message anyways, it just lets it fetch the new ones, so we
> need something to distinguish what is considered "new ones" to the user, because that does not necessarily mean "newly
> received messages on this device""

**D23. Read state is stored as the chainable frontier.** *Owner.*

> "Could we store the chainable frontier there? that should be the most accurate description of what the user has read"

*Rejected:* the current timestamp. A message written offline at 10:00 that arrives at 10:10 counts as read if you opened
the room at 10:05.

**D24. A room is read only while someone is reading it.** *Owner.* Told that an open room is marked read even with
nobody
at the PC, which would silence the phone:

> "Yes, we definitely need to do that"

**D25. Read state travels in the message envelope.** *Owner.*

> "I think the message envelope as you suggest is good"

It must reach a phone that syncs after the PC is off, so it needs relay copies; the owner had asked whether it should be
"fire and forget or something that goes through relays". *Rejected:* a SYSTEM packet (no end-to-end encryption, no
relay copies), a room message (kept forever), and the self room, of which the owner said "it may not need to be as
robust" and which `docs/modules/self-room.md` §3 rules out for read markers.

**D26. "Loading new messages".** *Owner* for the idea, *Agreed* for the form.

> "I think it can alert anyways, possibly show "loading new messages" in that case, unless that is problematic … or just
> reuse the gap machinery that if the core knows there should be messages there, but it has no information about them,
> to
> show the Gap, which the gui renders as "Loading new messages""

*Agreed:* the core's pending syncs already know, so they drive it, but the `Gap` item does not fit (§4.3). Alerting
anyway is right after a wake. On a periodic sync the unknown messages in a read position are ones already read, so the
phone waits up to about 10 seconds first.

**D27. Declining a call is a SYSTEM packet to your own devices.** *Owner.*

> "we do need a message for that as well, but I don't think it has to be the outbox-relay kind, just a systemEnvelope?
> All ringing apps should be online at that point, so there is no need"

### Settings and numbers

**D28. Detailed notification settings.** *Owner.*

> "Let's have quite detailed settings on what to do with the notifications, because each user may want something
> different - for example the shutdown behaviour."

The options and defaults in §6 are *Agreed*.

**D29. Where a setting lives.** *Owner.*

> "the settings that influence the core, should be added to the appropriate config in the appropriate layer and that can
> then be tweaked from the settings, but it does depend on the concern, if it is a gui concern (nothing in the "data
> access layer" core and not concerning the network transfer itself), it should go to the gui settings"

**D30. An invented value is not a constant.** *Owner.*

> "The criterion is essentially that if it is an invented value, it most likely should not be a constant"

Protocol constants are for things "like key lengths etc", and sizes that depend on limits are derived "like text message
length".

### Order and privacy

**D31. `headless` merges first.** *Owner.* An earlier message put that merge after this work; this one replaces it:

> "Ok, then I will merge it after the design doc is written, but before it is implemented."

**D32. Google cannot tell a call from a message.** *Agreed* ("That makes sense"): no marker, and one expiry for both.
*Accepted cost (Agreed):* relays and providers may guess when someone leaves their PC.

**D33. The core exposes the state it has; the GUI decides how to show it.** *Owner.*

> "I don't think it makes sense to add another state to the core , because this is a gui concern … maybe we can apply
> that policy everywhere - the network exposes the existing state and gui handles the display, core config only changes
> the things directly in the core and we limit new states that support some gui views to a minimum"

It is now a project standard (`frontend/gui-boundary.md`). Here it means that the "loading" line, its time limit and
what a phone has alerted for stay out of the core.

**D34. A value on the wire has a reader.** *Owner.*

> "Just make sure something reads it on the other end, I did already clean up some of the values which are supposed to
> be
> nice and informative, but nothing reacts to them or they get grouped with other values and end up doing nothing"

Also a project standard (`protocol/envelope.md`). It is why a provider's detailed failure (bad key, used-up quota) stays
on its own status screen, and only what changes the sender's next step is sent.

*One deliberate exception (Owner):* `PushWake.sealedPayload` stays, though nothing reads it yet:

> "We can leave the sealedPayload for later, explicitly mark it as future proofing"

It is reserved for [Stage 2](#stage-2-undecided). Don't remove it as unused, and don't start using it before that is
decided.

### Details settled later

| #   | Detail                                                                                                                                                                                          | Why                                                                                                                                                                                 | Phase |
|-----|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------|
| U1  | `minSdk` goes from 28 to 31                                                                                                                                                                     | follows from D16: before Android 12 the job must show a notification, so this removes that code                                                                                     | 3     |
| U2  | Active/away shares one packet with declined calls. The conversation had it as a bit in the ping                                                                                                 | the ping goes to everyone, so a mistake would leak it; D27 needs a packet anyway                                                                                                    | 5     |
| U3  | "Notify my phone" and "When I quit with unread messages" are core settings; the other notification settings are the GUI's. An earlier draft had both in `UiPreferences`                         | they decide whether a wake is sent, which is a network action (D29). The GUI only says what deserves an alert                                                                       | 5     |
| U4  | Forwarding UnifiedPush is not announced on the chain                                                                                                                                            | a device that doesn't forward answers `DECLINED`, which the loop already handles                                                                                                    | 2     |
| U5  | Providers post only to public `https` addresses and follow no redirects. The check sits in the WebPush client, where it connects. The URL stays in the phone's push target, not in its services | every desktop now posts to URLs that members supply. Services are what a device offers others; a push target is how to reach it                                                     | 2     |
| U6  | `PushWake` loses its urgency label, and the provider has one short coalescing window                                                                                                            | both kinds already go out at high priority, and calls stay fast through the sender's own timing (§1.3), so nothing needs the label once D32 holds                                   | 2     |
| U7  | If the sending device can itself push to the phone (it holds a key for the phone's Firebase project, or forwards UnifiedPush), it does so instead of asking another device                      | one hop fewer                                                                                                                                                                       | 2     |
| U8  | What a phone has already alerted for is one position per room in the GUI's preferences, not a core table                                                                                        | only that phone's GUI needs it (D33). It must be stored, or a notification swiped away would return with the next wake                                                              | 4     |
| U9  | The GUI hides the "loading" line after 2 minutes, while the sync goes on. The core only lists the rooms that miss messages                                                                      | a message nobody has would show it forever; the core already knows what is missing (D33)                                                                                            | 4     |
| U10 | Every starting value in §6                                                                                                                                                                      | to be measured                                                                                                                                                                      | all   |
| U11 | A new NACK reason, `UNAVAILABLE`                                                                                                                                                                | the sender asks the next provider now and may ask this one again later. `DECLINED` rules it out for this wake, `EXPIRED` would be untrue, and silence costs a whole attempt timeout | 2     |

---

## Walkthroughs

How the pieces work together. Use them as acceptance cases.

1. **Phone asleep, PC off.** Ann writes to Ben. His phone's row finds no link, and none of his desktops is linked, so
   the wake is owed at once. Ann's device asks its most reliable linked provider. The provider pushes, then ACKs. The
   phone's job starts, Tor connects, Ann's outbox delivers, and the phone alerts. 30 seconds after the last message the
   phone stops.
2. **Broken provider.** As above, but the provider ACKs and nothing arrives. After the arrival wait Ann's device asks
   the next one, or the same one once more if it is the only one. The first stays behind the others until a phone it
   woke shows up.
3. **Ben plays a game with YapYap open.** His PC ACKs, so Ann's device cancels the wake. The PC is active, so only the
   PC alerts. If the phone happens to sync, it hears "active" from the PC and stays quiet.
4. **The Discord case.** Ben's PC starts YapYap by itself and he leaves for work. The PC locks or sits idle for 2
   minutes: away. Ann writes; the PC ACKs, sees that Ben is away, and wakes his phone.
5. **He leaves with unread messages.** The PC alerted but Ben had gone to make tea. When the PC turns away, it hands
   those messages over once, and the phone alerts even for messages it had already fetched quietly.
6. **Read, then shut down.** Ben reads everything and turns the PC off. The read state went out with relay copies.
   Ten minutes later the phone's periodic sync fetches the messages and the read state, and does not alert.
7. **PC crashed a minute ago.** Its link still looks open. No ACK comes within `pushDesktopAckWait`, so Ann's device
   wakes the phone.
8. **A call.** Ann calls. All of Ben's phones are woken and his PC rings at once. He declines on the PC, and the phone
   stops, or never starts if it links to the PC before it hears of the call.
9. **Two PCs.** Ben works on one while the other idles at home. Both ACK. The idle one sees that the other is active and
   does not wake the phone.
10. **Nobody can wake him.** No provider is linked. Ann's DM shows the quiet line. A provider links later, is asked at
    once, and the line goes away.

---

## 1. Sending a wake

### 1.1 What asks for a wake

A text message to another account, and a call that starts to ring. Reactions, room events, receipts, friend requests
and space invitations do not: those wait until the app next syncs or opens (owner decision). The orchestrator says so
with a flag on the send, as today; the router never looks at content.

### 1.2 When a wake is owed

**Messages** use the triggers that make relay copies (`OutboxProcessor`: no link, a failed dispatch, no ACK within
`relayBackupAfter`), so an open link that is really dead no longer suppresses the wake. A wake to phone P for message M
is owed when a trigger fired for P's outbox row and no desktop of the same account has ACKed M:

- No desktop of the account is linked: owed at once.
- A desktop is linked: owed after `pushDesktopAckWait` unless a desktop ACKs M first. A sender that closes earlier
  doesn't wait that long: once relays have its messages, the wake is owed for each that no desktop has ACKed.
- A desktop's ACK clears the marker on the rows of that account's phones for the same message, so a later ACK still
  cancels a wake not yet sent.

A relay's ACK confirms a relay copy, so it never counts. Neither does another phone's or a headless device's ACK. For
this `DeviceDirectory` must tell the router a device's type, which the identity tables already hold.

The outbox row carries a **wake marker** (not wanted / wanted / owed) beside `relay_backup`, so a restarted sender
continues. A message deferred because its crypto session is not ready has no row; its wake lives in memory only.

**Calls** are owed as soon as ringing starts, whatever links look open, and end with the ring window. They are never
persisted.

### 1.3 The retry loop

Wakes run on `CandidateRequestCore`, the loop that already asks devices for syncs and files. Three changes make it
general, and syncs and files must behave exactly as before:

1. **Candidates are devices.** `CandidateStrategy.candidateAccounts` and `idsWithCandidate(account)` become device
   based. The sync and file strategies do their account lookup themselves.
2. **Retry timing belongs to the strategy.** Today's 30 s, doubling to an hour, becomes the syncs' and files' config.
3. **The picking order is already pluggable** (`SyncPeerPolicy`). Wakes use linked devices only, ones that did not
   just fail first, then by reliability (`PeerAvailabilityRegistry`).

The wake strategy:

| Part                                       | Value                                                                                                   |
|--------------------------------------------|---------------------------------------------------------------------------------------------------------|
| Key                                        | the phone, and whether it is a message or a call wake                                                   |
| Ledger                                     | in memory, rebuilt at start from outbox rows that owe a wake                                            |
| Candidates                                 | the providers that can reach this phone (§2)                                                            |
| Attempt                                    | a call, as a large file's pull: has the provider push, then waits for the phone; a phone that shows up ends it |
| Asking another provider                    | a `PushWake` through the outbox with a short lifetime; its ACK means "the push service accepted it"     |
| `DECLINED`                                 | the provider cannot send for this phone: not asked again for this wake                                  |
| Other NACK, expiry, or a wait that ran out | the next provider                                                                                       |
| Wanted while                               | the phone has not linked or ACKed, the message has not expired, the ringing has not ended               |

Many messages to one phone are one entry. If this device is itself a provider for the phone, it is one of the
candidates and goes first, without a packet; if that fails, the loop asks the others.

**No tests and no score for providers** (owner decision). A provider works when the phone shows up. One that accepted
a wake with no result goes behind the others, in memory, until a phone it woke shows up.

**A phone that is off** makes every provider look silent. Each provider that accepted is asked once, and a phone gets
at least `pushWakeMinPushes` (2): when no other provider can push, the same one pushes again after the arrival wait. Then
the entry rests until a new message arrives, an untried provider links, or the phone connects. The push service holds the
accepted wake meanwhile. An endpoint that only alerts gets one push (§2.2). *The second push was added 2026-12-25:* a phone's system can stop the app right after a push
that did arrive, and the next push starts it again.

### 1.4 The provider's side

`PushGatewayService` keeps its checks: the source is an active member, and the target is active with a push target this
device can serve. What changes:

- It ACKs only after Google or the UnifiedPush server accepted the push ("ACK means processed"). A temporary failure
  gets a new NACK reason, `UNAVAILABLE`: the sender drops the packet and asks the next provider. A target it cannot
  serve, or a token the service calls gone, gets `DECLINED`.
- A repeat for the same phone within `pushGatewayCoalesce` is ACKed without a second push. One short window covers
  messages and calls. Only an accepted push opens it: a wake that arrives while another is being sent waits for that
  result, and is sent itself if the first failed. A call is therefore never lost to a message's failed push.
- A cap on sends in flight stays.

### 1.5 When nobody can wake them

If a message's wake has had no linked provider to ask for `unwakeableAfter`, or all that are linked have declined for that
long, the core lists the account in a
`StateFlow` on `runtime.push` (`unwakeableAccounts`), unless another phone of the account needs no wake. The
GUI shows one quiet line in that DM ("Their phone can't be notified right now. They'll get this when it next syncs.").
It shows in DMs only and clears by itself.

---

## 2. Providers and targets

### 2.1 Firebase

A phone registers with **one** Firebase project, using its public client identifiers, and gets a token. A provider
sends to that token with a service-account key. The phone never sees the key and never learns whose key was used.

- **The phone publishes its project, not a provider.** `PushTarget.Fcm` holds the project ID and the token. Every
  device whose `SetDeviceServices` entry offers that project is a candidate.
- **Several providers can serve one project:** with copies of one key, or each with its own key. For the second, the
  project's owner gives the other provider's service-account email the "Firebase Cloud Messaging API Admin" role in the
  Google console. So the setup stops refusing a key whose `project_id` differs (`ProjectIdMismatch`), and the sender
  posts to the configured project rather than the key's.
- **Setup offers to join** a project the network already has, before creating a new one, and shows the email its owner
  has to approve.
- **One check when the volunteer saves:** a validate-only send, which Google checks without delivering. A failure is
  shown there, since nobody else would tell them the key is wrong. Nothing is stored and it is not repeated.
- **Choosing a project** is automatic. A phone keeps its project while any provider offers it. Otherwise it takes the
  one with the most providers, ties by lowest project ID. The user may pick one. A change restarts the idle process,
  since Firebase cannot switch projects in a running one.
- **A phone withdraws only what it knows is unused.** Until its node has read the providers it leaves the token and the
  target alone, and a registration that failed or was refused is tried again while the node runs (`PushRetry`).

> **Not tried yet:** sending with another project's key is documented by Google but untested here. Test it with two real
> projects before building the join flow. If it fails, providers of one project share a key, and the rest stands.

### 2.2 UnifiedPush

For phones without Google services, or by choice. A distributor app (ntfy, Sunup and others) gives a unique endpoint
URL.

- **Always through a provider,** on the same loop. Senders no longer post to the endpoint themselves, which showed
  their address to the push server.
- **Any linked desktop or headless device is a candidate.** They forward by default (`forwardUnifiedPush`, a user
  toggle). Nothing is announced on the chain: a device with it off answers `DECLINED`, and the loop moves on.
- **VAPID is removed:** its key, keyring slot, field in the service entry, and VAPID-only gateways. A VAPID endpoint
  accepts one key only, which would stop providers from replacing each other. The spike met no distributor that needs
  it. If one does, the phone says that distributor is not supported.
- **The endpoint is untrusted input,** and every desktop now posts to it. A provider posts only to `https` URLs that
  resolve to a public address, and follows no redirects. The WebPush client checks this where it connects, since only
  there is the address known. The URL itself stays in the phone's push target.

**Endpoints that only alert.** iOS lets only Apple's push wake an app, and that needs a paid developer account. There an
app such as [Bark](https://github.com/Finb/Bark) tells the user instead: it shows a notification for whatever is posted to
its address, and a tap opens YapYap. Such an address is a push target of its own kind, `PushTarget.Alert`, which holds
nothing but the endpoint.

- **The same devices post to it,** under the same setting (`forwardUnifiedPush`), on the same loop and through the same
  HTTP client as UnifiedPush. It is a bare POST: the address says all that the notification shows.
- `PushService.registerAlertTarget` sends one trial through that client and publishes the target once it is accepted.
  The client refuses a server without a public address, since no provider would push there either.
- **One accepted push ends the wake,** since such a target doesn't wake its device (`PushTarget.wakesDevice`), which every
  kind of target says of itself. `DefaultPushWakes` then clears the rows' wake markers, so a message alerts once and the
  next message alerts again.
- **A version without this kind** reads the target as unknown and pushes nothing, as a sender and as a provider. Once
  updated, it takes the target from the chain when the global fold next commits.
- The core knows nothing of Bark. The GUI builds the endpoint from the address the user pastes (`BarkAddress`), with the
  fixed text in its query, and a fixed id by which a notification replaces the last.
- The iPhone's user installs Bark and pastes its address, an exception to D2 (Owner, 2026-12-25) that only a paid account would end.

### 2.3 What a push carries

Nothing but a version. The message/call marker goes, and both kinds use the same priority and expiry, so the push
service cannot tell them apart. That priority is high for both, as today. An expired call's wake
arriving late does no harm: the phone syncs and shows a missed call. `PushWake` loses its urgency.
Its `sealedPayload` is **future-proofing**: kept on purpose, always null and read by nobody until
[Stage 2](#stage-2-undecided) is decided.

### 2.4 Where the setup lives

*Owner (2026-12-23), on a first version that gave a relay its key through the settings and the desktop through its keyring:*

> "It would be nice to have it like the turn server, but then the desktop side uses a different path, I don't like those
> weird exceptions that almost everything works the same, but this one thing uses a completely different separate
> structure. What can we do about that? Maybe in general, keeping the service data inside the settings is a bad idea and
> it should get a separate file instead?"

> "Yes, this is a good idea, I think it is fine if the key stays in a file since relays most often won't get a proper
> keyring on a headless linux on a raspberry pi."

So a provider's setup is the `[pushGateway]` table of `services.toml` in the data directory, beside the TURN server's
([`../headless/plan.md`](../headless/plan.md) §9.2), on a desktop and a relay alike. The first four values are in the
Android app's `google-services.json`, the last is the service account's whole key file, between TOML's literal quotes:

```toml
[pushGateway]
projectId = "…"        # project_info.project_id
senderId = "…"         # project_info.project_number
applicationId = "…"    # client_info.mobilesdk_app_id of the org.yapyap client
apiKey = "…"           # api_key.current_key of the same client
serviceAccount = '''
{ … }
'''
```

- **One path.** `HostedServicesStore` reads and watches the file, `DeviceServicesPublisher` publishes the four identifiers
  from it, and the sender takes its key from it. The desktop's form asks Google about the key and then writes the file.
- **A file edited by hand has no form to say what is wrong.** So Google is asked about every key the file
  brings (`PushGatewayKeyCheck`), once, and the answer is logged; nothing else depends on it. A push that Google refuses
  later is logged as well.
- **A file that can't be read changes nothing** until it is mended: the gateway stays on the chain. After a restart it has
  no key until then, and answers `UNAVAILABLE`.
- **The key is in the file in plain text,** like a TURN server's credential, and readable by the user alone. A relay's
  keyring is a file too, so this exposes no more than that does.
- **Home Assistant:** the add-on's two options take the two files' whole contents, and `run.sh` picks the identifiers out
  and writes the table once all five values are there.

---

## 3. The phone

### 3.1 Waking

Every wake, FCM or UnifiedPush, enqueues **one expedited WorkManager job** with `NetworkType.CONNECTED` (without it the
app has no network in Doze). The job runs the node, and WorkManager holds the wake lock. `NodeService` runs in the
foreground beside it (D14, changed 2026-12-25), so that a phone maker's battery manager does not freeze the app before Tor
connects. The push lets the app start it from the background; where Android refuses, the job runs alone. It stops once
something came and nothing followed for 2 seconds (`IdleTimes.settle`; not while a sync, a wake or a ringing call holds the
node), with the run, or after the give-up time if the job has not started. This fixes two faults: the old wake window held no wake lock, and a wake that arrived
while an earlier job was still queued was swallowed. A new wake replaces a job that has not started and extends a
running one.

- **`minSdk` goes from 28 to 31.** Before Android 12 an expedited job must show a notification, and the oldest phone
  expected is on Android 13. Raising it removes that path rather than maintaining it.
- `onDeletedMessages` (Google dropped a backlog) counts as a wake.
- The foreground service also runs for calls in progress and in the always-on mode.

### 3.2 When it stops

`BackgroundRunner` decides, from what the core reports.

- **Idle timer, 30 s.** It starts at the first link, and every meaningful packet resets it: messages, sync replies, file
  data, call presence. Pings, ACKs and other upkeep do not.
- **Held open** by a ringing or active call, a sync that is running **or waiting for its first attempt**, and a wake
  this phone still owes for a message it sent.
- **Gives up after 3 minutes** without a link, or without progress on what holds it open.

Waiting syncs must count, because a new sync is first asked only after `syncGracePeriod` (60 s), longer than the idle
timer. Without that rule the phone would stop before asking for a message it knows it lacks.

The same rule replaces the fixed 3-minute window of the periodic sync and the 1-minute linger after the app closes.

### 3.3 What it alerts for

A message is **new until you have seen it on any of your devices** (§4). The phone keeps, per
room, the position up to which it has alerted. It is the GUI's state and lives in its preferences, since the process
ends between wakes and a notification you swiped away must not come back.

- **After a wake:** alert at once for everything unread and not yet alerted, including messages an earlier sync fetched
  quietly.
- **On a periodic sync:** if a desktop of yours is linked and says you are active, stay quiet. Otherwise alert, but if
  a read position names messages this phone lacks, wait up to `readCatchUpWait` (10 s) for them, since those are
  messages you have already read.
- Alerts are cleared when the message is read elsewhere.
- If the run ends knowing that messages are missing, it shows "You may have new messages".

---

## 4. Read state

### 4.1 What is stored

Per room, the **read frontier**: the DAG tips you have seen, meaning those messages and everything before them. It
replaces the GUI's `lastReadAt` time and lives in the core's database, orchestrator-owned.

- A message is unread when another account sent it and it is not the read frontier or an ancestor of it. A late message
  written offline therefore stays new, whatever its timestamp, and clocks do not matter.
- The core computes unread with the same kind of bounded walk `DeliveryTracker` does.
- Two frontiers merge by union, dropping tips that are ancestors of others. Merging is idempotent and order-free.
- Thread replies count as read with their room, as today.
- A message held without part of its history cannot be a tip, since that would cover earlier messages nobody has seen.
  Reading a room with such messages stores them as **partial** tips, with the **holes**: the messages missing then. A
  partial tip covers everything before it except what lies past a hole, so a message that fills a hole later is new.
  Both stay on the device; only tips travel.
- A device stores, per room, whether it knows what the account had read before the device existed. It knows when the
  account joined the room later than that, or when a device that knows has told it, and passes this on. Until then, or
  while a tip it was told of is still on its way, what is older than the device counts as read.

**Marking read** saves where the room's held history ends now, and only when all of these hold: the room is open with
nothing over it, the window is focused, the user is active (§5.1), and the view is at the bottom. Today an open room is marked read with
nobody there, which would silence the phone. This is fixed first.

**Starting points.** At the upgrade, everything held counts as read. In a room you join, everything before your join
does. On a new device, everything older than the device does, until another of your devices sends its read state.

### 4.2 How it travels

A new `MessagePayload` family, `READ_STATE`: rooms with their read frontiers. It goes through the message envelope to
the account's own devices, end-to-end encrypted, with retries and relay copies, and enters no DAG. Space offers already
travel this way. A device accepts it only from its own account.

- Sent when you go away or quit, for the rooms that changed.
- Sent soon after a change while another own device is linked.
- Sent whole when another own device links.

An unknown tip is kept, and requested through the path a ping's unknown tip takes (`requestFrontierSync`), with the own
account as a candidate.

The self room is not used: it keeps everything forever, and `docs/modules/self-room.md` §3 rules out read markers there.

### 4.3 "Loading new messages"

The core already stores which messages it is missing (`pending_syncs`). It exposes that as a read-only list of rooms,
leaving out older holes, which the chat already shows as a `MessageDisplayItem.Gap`. A `Gap` does not fit here, since it
sits before a later message and here the newest are missing.

Everything else is the GUI's: the line "Loading new messages…" at the bottom of the chat, hiding it after 2 minutes
while
the sync goes on, the 10-second wait of §3.3, and "You may have new messages".

---

## 5. Active, away and handover

### 5.1 Active or away

Desktops only. The GUI reports how the device is used, its `DeviceUse`, and a desktop that is `IDLE` or `LOCKED` is away; what others
are shown reads the same report on its own ([`shown-status.md`](../shown-status.md) §2). Away means the screen is locked, or there
was no input anywhere on the computer for the set time (2 min by default). Playing a game with YapYap in the background
is active.

| Platform         | Idle time                                       | Lock                                   |
|------------------|-------------------------------------------------|----------------------------------------|
| Windows          | `GetLastInputInfo`                              | the session's lock flag, asked every 5 s |
| GNOME            | Mutter's `IdleMonitor` over D-Bus               | the screen saver's signal              |
| Wayland (others) | the compositor's `ext_idle_notifier_v1`         | the freedesktop screen saver interface |
| KDE on X11       | the freedesktop screen saver interface          | the same interface                     |
| Elsewhere        | input inside YapYap only                        | the freedesktop interface, if there    |

KDE refuses to tell the idle time over D-Bus on Wayland, so `WaylandIdle` asks the compositor on a connection of its own.
A program that keeps the screen on, such as a playing video, counts as input there. KWin ignores real input meanwhile, so
whoever was away when a video started by itself stayed away while using the computer (seen on KWin 6.8.4). Therefore
`WaylandIdle` also asks for input alone, which version 2 of the interface tells: the first input ends being away, and
watching a video still isn't being away. With version 1, input inside YapYap ends it. The fallback errs towards waking the
phone too often. The log says with each change whether the desktop was `IDLE` or `LOCKED`. Tried on KDE Wayland only: idle
on a KWin of its own, the lock on a laptop (2026-12-29).

**Game controllers** are input too, but the systems leave them out of the idle time, so a desktop reads them itself every 5 s
(`controllersIdle`): use is a button that changed, or a stick moved further than a worn one drifts, since the last look. A
controller that is only plugged in, or a flight stick's switch left on, doesn't keep anyone active. On Linux
they are the kernel's `/dev/input/js*`. On Windows they are XInput for Xbox controllers and `joyGetPosEx` for others,
since that one tells about newer Xbox controllers only to the window in front.

### 5.2 One packet between own devices

`OWN_DEVICE_STATE`, a new SYSTEM packet: whether the sender is active, and which calls ringing now its user declined.
It goes only to the account's own devices, only over open links, when either changes and whenever an own device links.
It asks for no ACK and gets no relay copy. A receiver ignores it from any other account.

- Active/away is not a bit in the ping, because the ping goes to everyone. In its own packet, nobody else can receive
  it by mistake.
- Only a desktop counts as active. One whose "Notify my phone" is "always" says it is not, so the phones alert.
- When a desktop's last link closes, what it said holds for `ownDeviceGrace` more, so a short interruption between two
  PCs wakes no phone (walkthrough 9). A desktop that logs off no longer counts as active at once.
- The calls declined on a device that left stay declined for `ownDeviceDeclinesKept`, which is at least the ring window:
  only a device that is still there takes a decline back.
- A device stops telling before it logs off, and a state sent before a log-off that comes after it does not count.
- A state sent over a link that then closed is sent again over the one that is left.

**Declined calls.** Declining stops the ringing on all your devices. Ringing devices are online, so a link is enough. A
phone still waking up gets the state when it links. It must keep a decline for a call it has not heard of yet, for
`callRingWindow`. If it links to the caller first, it rings briefly.

### 5.3 Handover

Two parts, each deciding what it knows:

- **The GUI says what deserves an alert.** Its notifier already judges mutes and focus, and passes each such message to
  the core.
- **The core decides whether to wake the phones.** It knows whether the user is active here or on another own desktop,
  what has been read, and the "Notify my phone" setting. It keeps the passed messages in memory until they are read or
  handed over.

With "when I'm away", it wakes the account's own phones when such a message arrives and the user is away, and when the
user goes away with such messages unread. With "always" it wakes them at once, active or not. With "only when this PC is
off" it never does. Quitting hands over what is left only if that setting is on.

- Muted rooms are skipped.
- Each message is handed over once per run, so old unread messages do not wake the phone every time you step away.
- If another own desktop is linked and active, nothing is sent, unless the setting is "always". If several are away,
  each
  may send; the phone treats the wakes as one.
- The wake is an ordinary entry in the loop of §1.3, wanted until the phone links.

**Accepted gap:** if the desktop loses power after confirming a message and before handing it over, the phone finds it
at its next periodic sync.

---

## 6. Settings

A setting goes to the core's config of the layer that reads it if it changes what the core stores or sends by itself.
What to show and when to alert is the GUI's (`UiPreferences`).

| Setting                           | On                | Options (default first)                            | Lives in                             |
|-----------------------------------|-------------------|----------------------------------------------------|--------------------------------------|
| Notify my phone                   | desktop           | when I'm away · always · only when this PC is off  | `OrchestratorConfig`, a `USER` field |
| Away after                        | desktop           | 2 min · 1 · 5 · 10                                 | `UiPreferences`                      |
| Locking the screen counts as away | desktop           | on · off                                           | `UiPreferences`                      |
| When I quit with unread messages  | desktop           | do nothing · send them to my phone                 | `OrchestratorConfig`, a `USER` field |
| While I'm active on a PC          | phone             | stay quiet · alert anyway                          | `UiPreferences`                      |
| Alert me for                      | phone             | all messages · DMs and mentions                    | `UiPreferences`                      |
| Show message text                 | phone             | always · not on the lock screen · never            | `UiPreferences`                      |
| Ring here for calls               | both              | always · unless I'm active on another PC            | `UiPreferences`                      |
| Forward UnifiedPush for others    | desktop, headless | on · off                                           | `RouterConfig`, a `USER` field       |

"Only when this PC is off" needs no message to anyone: the desktop confirms messages and hands nothing over. When a PC
is off, senders cannot see its settings, so a message in a muted room still wakes the phone, which then stays quiet.

The test for each row: does the value change what the core sends or stores? "Notify my phone" does. The others change
only this device's own alerts, or when the GUI reports the user as away.

"Notify my phone" has three options, and the core's settings know only toggles, numbers and periods today, so
`wiring/SettingFields.kt` gains a choice type.

### New config values

The values are starting points, to be set by the [real-phone matrix](#real-phone-matrix). *Owner (2026-12-23), on the
retry timings:* "I think they should be network policy". So the wake and own-device timings, and `candidateRetryDelay`
with its cap, are `NETWORK` fields: the policy file can tune them without a release, and the app shows them read-only.
The rest are local mechanics, not shown ([`../updates.md`](../updates.md) §3 has the class of each).

| Field                                    | Start                            | Layer         |
|------------------------------------------|----------------------------------|---------------|
| `pushDesktopAckWait`                     | 10 s                             | router        |
| `pushWakeMessageAttemptTimeout`, `…Call…` | 30 s / 5 s                      | router        |
| `pushWakeMessageArrivalWait`, `…Call…`   | 60 s / 15 s                      | router        |
| `pushWakeMinPushes`                      | 2                                | router        |
| Wake retry: `candidateRetryDelay` (message), `pushWakeCallRetryDelay` | 30 s doubling to 1 h / 5 s fixed | router |
| `pushGatewayCoalesce`                    | 5 s                              | router        |
| `pushGatewaySendTimeout`, `pushGatewayMaxInFlight` | 20 s, 8                | router        |
| `ownDeviceGrace`                         | 30 s                             | router        |
| `ownDeviceDeclinesKept`                  | 90 s, at least `callRingWindow`  | router        |
| `deviceStateReorderSpan`, `deviceStateRetryDelay` | 5 s, 10 s                   | router        |
| `unwakeableAfter`, `unwakeableRecheck`   | 1 min, 1 min                     | router        |
| `InputConfig`: `pollInterval`, `retryAfter` | 5 s, 1 min                    | GUI (desktop) |
| `readCatchUpWait`                        | 10 s                             | GUI           |
| Idle timer / give-up                     | 30 s / 3 min                     | Android shell |
| `catchUpHintWindow`                      | 2 min                            | GUI           |

### Constants to move first

Rule (owner, 2026-12-21): **an invented value is not a constant.** A number stays one when a format, an algorithm or an
outside specification fixes it, or when every device must agree on it, such as the longest reaction or file name.

Phase 1 moved these. Phase 3 replaced `BackgroundRunner`'s `LINGER` and `SYNC_WINDOW` with `IdleTimes`.

| Config                 | Fields                                                                                                                                                                                                        |
|------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `RouterConfig`         | `candidateRetryDelay` and `candidateMaxRetryDelay` (30 s doubling to 1 h), `candidateDuePage` (10), `signalLifetime` (10 min), `logOffTimeout` (8 s), `transferTicksPerSweep` (3), `initialReliability` (0.5) |
| `OrchestratorConfig`   | `deliveryMaxPendingChecked` (200), `deliveryMaxWalk` (5,000), `deliveryClockSkewSlack` (10 min), `callPresenceExpiryFactor` (2.5)                                                                             |
| `TorBackendConfig`     | `socksReopenTimeout` (10 s), `socksReopenPoll` (150 ms), `descriptorFetchStallPoll` (1 s), `probeTimeoutsBeforeRefresh` (2), `reachabilityRecheckAttempts` (3)                                                |
| `WebRtcBackendConfig`  | `eventReplayDepth` (256), `bufferedAmountRecheck` (250 ms), `minVideoBitrateBps` (30,000)                                                                                                                     |
| `NetworkMonitorConfig` | `pollInterval` (2 s), `settlePolls` (2), `wakeGap` (30 s)                                                                                                                                                     |
| Account settings       | `friendRequestCooldownDays` (30)                                                                                                                                                                              |

Purely visual numbers may stay beside their screens.

---

## 7. What others can learn

| Who                  | Learns                                                                                                          |
|----------------------|-----------------------------------------------------------------------------------------------------------------|
| Google               | A phone on this project was woken, when, and by which provider. Not by whom, for what, or whether it was a call |
| A UnifiedPush server | The endpoint, the time and the provider's address                                                               |
| A Bark server, Apple | As above, and that the phone uses YapYap: the notification's fixed text says so                                 |
| A provider           | Which member asked to wake which phone, and when                                                                |
| Relays               | That a device sent something to another of the same account, often when its user leaves                         |
| Other members        | Every phone's token or endpoint, from the chain, as today. Not whether anyone is active                         |

Accepted: relays and providers may guess when someone leaves their PC, because read state and handovers are sent then.
Secrets stay on the provider, and tokens and endpoints are never printed.

---

## Build order

Rules for every phase:

- Read this document whole, then `CLAUDE.md`, `.maister/docs/INDEX.md` and the standards named by the phase.
- Interfaces are paired with `Default*` implementations. No star imports, and no extension functions on the project's
  own types. Test doubles are written by hand; no mocking library.
- Fix tests rather than bending production code to a fake. Wire and schema changes need no backward compatibility
  before the first fleet, but a schema change always ships with a migration.
- Never print a token, endpoint or key.
- Checks: `./gradlew -PenableAndroid=true check :core:testAndroidHostTest :composeApp:testAndroidHostTest`. New public
  core types go on `PublicApiSurfaceTest`'s list, and on `GuiApiBoundaryTest`'s if the GUI uses them.
- Update the docs, and the code comments that cite the old P-numbers, in the same change. Tick the phase here.

Paths below are under `core/src/commonMain/kotlin/org/yapyap/` unless they start with `composeApp` or `androidApp`.

### - [x] Phase 0: merge `headless` (owner, D31), done 2026-12-23

`headless` reached `master` and shipped in v0.4.0, so its format stayed as released and the push parts, never released,
moved around it:

1. One `SetDeviceServices` event (kind 11) and one `device_services` table. `IceServer` keeps entry kind 1, and
   `PushGateway` became kind 2. `SetPushTarget` stays kind 10.
2. Migration 8 is the released one. `device_push_targets` is migration 9.
3. `DeviceServicesPublisher` is the only publisher of the list: the ICE server from the settings and the push-gateway
   entry are each changed without touching the other.
4. The relay's trimmed Java runtime gained `java.net.http`, which the push senders' HTTP client needs. Gone again with
   phase 2, which uses OkHttp.
5. The release feed (`tools/pages/release-feed.jq`) takes the APKs of both flavors (`../updates.md` §4.5), and still the unflavored one of releases
   up to 0.4. It publishes nothing for any platform while an expected file is missing.

Left for phase 2: `DeviceServicesPublisher` takes over the reconcile step of `PushGatewayBootstrap` when the import goes,
and H8 in `docs/modules/headless/plan.md` closes with it. **Kinds 11 and 12, entry kind 1 and migration 8 are released: don't
change them.** Not checked yet: a real relay and a desktop reading each other's services.

### - [x] Phase 1: constants to config (D30), done 2026-12-23

The values and their fields are in [Constants to move first](#constants-to-move-first). No behaviour changed, and none
became a setting. `wakeGap` must exceed `pollInterval`: `NetworkMonitorConfig` checks that itself, since
`ConfigInvariants` holds relations between two layers. The rule is in the `config-and-limits.md` standard.

The owner decided on 2026-12-23 that `candidateRetryDelay`, `candidateMaxRetryDelay`, `signalLifetime` and
`initialReliability` are set by the network's policy, like the wake timings (§6).

### - [x] Phase 2: sending (D4–D8, D10–D13, D32, U4–U7), done 2026-12-23

Standards: `protocol/delivery.md`, `protocol/envelope.md`, `architecture/layering.md`, `backend/persistence.md`,
`backend/events.md`.

**2a. Generalize the loop** (`routing/candidate/`), as its own commit.

1. `CandidateStrategy.candidateAccounts(id)` becomes `candidateDevices(id): List<PeerId>`, and
   `idsWithCandidate(account)` takes a device. The sync and file strategies leave the local device out.
2. `MessagePullProcessor`, `FileRequestStrategy` and `LargeFileStrategy` do the account lookup themselves. `onLinkUp`
   passes the device through. Reopening a declined candidate stays account-based for syncs.
3. The backoff comes from the strategy.
4. `CandidateCoreTest`, `SyncRetryProcessorTest`, `FilePullProcessorTest`, `LargeFileStrategyTest`,
   `DefaultSyncPeerPolicyTest` and `SyncIntegrationTest` may change their setup, not what they assert.

**2b. The wire and the chain** (`protocol/envelopes/`).

1. `PushTarget.Fcm(projectId, token)`; `PushTarget.UnifiedPush` loses its gateway device.
2. `DeviceService.PushGateway` loses its VAPID key, so its Firebase config is no longer optional.
3. `PushWake(targetDeviceId, sealedPayload?)`, without urgency. Keep `sealedPayload` and say in its KDoc that it is
   future-proofing for Stage 2: senders leave it null and providers ignore it (D34).
4. A migration for `device_push_targets`: `gateway_device_id` goes and the project ID comes. Existing targets can be
   dropped, since phones publish theirs again.
5. Round-trip tests for each type. Update `docs/modules/global events.md`.

**2c. The wake marker** (`Outbox.sq`, `routing/store/`, `routing/outbound/OutboxProcessor.kt`).

1. A column beside `relay_backup`: 0 not wanted, 1 wanted, 2 owed.
2. `OutboundMessenger` sets 1 on the rows of devices that have a push target, when the orchestrator asked for a wake.
3. The three places that call `backUpToRelays` ("no link", "retry", "no ACK in time") also raise the wake. It must not
   depend on `claimRelayBackup`: a wake is owed even when no relay was available.
4. If a desktop of the account is linked, wait `pushDesktopAckWait` before moving to 2.
5. When a desktop ACKs an `OutboxTag.Message`, set the marker to 0 on the same message's rows for that account's phones.
   Storing it there makes it survive a restart.
6. `DeviceDirectory` gains a device's type, which the identity tables already hold. A sent message that is `Deferred`
   has no row, so its wake is filed in memory only.

**2d. The wake strategy** (`routing/push/`), replacing `DefaultPushWakeDispatcher` and the sender's `WakeCoalescer`.

1. Implement the table in §1.3 as a `CandidateStrategy` whose attempts are calls (`AttemptExecutor.Call`), with an
   in-memory `CandidateLedger` rebuilt at start from rows marked 2.
2. Add `OutboxTag.PushWake` with stored code 6. Code 3 is missing from the list; don't reuse it.
3. After an accepted push the call goes on for the arrival wait. It then ends as unanswered, and the loop moves to the
   next candidate.
4. A provider that accepted without result is not asked again for this entry until a new message arrives (since
   2026-12-25 only after `pushWakeMinPushes`, §1.3). The strategy
   leaves it out of `candidateDevices`, because the loop itself asks silent devices again, only last. A provider whose
   phone showed up loses its "behind the others" mark.
5. If this device can push to the phone itself, the strategy names it as a candidate, `ReliableDevicePolicy`
   puts it first (U7), and the attempt calls its own `PushGatewayService`.
6. `onExhausted` returns false: with every provider declined, the entry waits for a new provider.
7. `CallPresenceService` files a call entry whatever links are open. The entry ends with `callRingWindow`,
   which the orchestrator passes along.

**2e. The provider** (`DefaultPushGatewayService`, `transport/push/`).

1. Hold the ACK until the push service answered, without blocking the inbound path:

   | Result | Answer |
      |---|---|
   | `Delivered`, or a repeat within the window | ACK |
   | `TokenUnregistered`, no key, not my project, forwarding off, source or target not active | `DECLINED` |
   | `AuthFailed`, `QuotaExceeded`, `Rejected`, `TransientFailure` | `UNAVAILABLE`, a new `PacketNackReason` (U11) |

   `nackActionFor(UNAVAILABLE)` is `REMOVE`, and it stays out of the loop's `DECLINES`, so the loop counts the provider
   as unanswered and asks the next. Today `SystemInboundHandler` returns `Success`, and so ACKs, before the push is
   sent. **Trap:** `sendDispositionForDuplicate` answers repeated packets; a repeat of a wake still being sent must not
   be ACKed early. The coalescing window opens on an accepted push only (§1.4): test a call that arrives while a
   message's push is failing.
2. `DefaultFcmClient` posts to the target's project, not the key's. Remove the `ProjectIdMismatch` refusal in
   `DefaultPushGatewaySetup` and the matching check in its reconcile.
3. Remove `VapidKeyPair`, `PushWakeMarker`'s urgency, `KeySlot.PushGatewayVapidPrivate`,
   `enableVapidOnlyGateway`, and the import (`PushGatewayImportSource`, `PushGatewayImportTypes`,
   `DefaultPushGatewayImportSource` and the import half of `PushGatewayBootstrap`).
4. `RouterConfig.forwardUnifiedPush`, a `USER` toggle, on for desktops and headless devices through
   `runtimeDefaultsFor`.
5. The public-address check in `DefaultWebPushClient` (U5), tested with loopback, private, link-local and redirecting
   addresses.
6. The validate-only send when a volunteer saves.
7. `AndroidPushManager` and `PushService`: register a project and token; `PushPrefs.preferredGatewayId` becomes a
   preferred project. The GUI parts that use the removed calls change with it: `PushGatewayPane`,
   `PushGatewayController`, `PushWakeRows`, `RefusalText` and their tests.

**Tests that must exist:** the first provider declines, stays silent, or accepts without result, and the next is asked;
no linked provider, then one links; a wake owed across a restart; a dead link; a desktop's ACK cancels, a headless
device's and a relay's do not; a call while a message entry waits; a phone that is off asks each provider once;
`UNAVAILABLE` lets a provider be asked again later, and `DECLINED` does not.

**Done when:** walkthroughs 1, 2, 7 and 10 (without the GUI line) pass as router tests.

**As built:** `PushWakes` (`routing/push/`) files the entries and holds the strategy; `DefaultPushWakesTest` has the
walkthroughs. The attempts were outbox entries at first, which needed hooks in the shared loop for the wakes alone; as
calls (since 2026-12-24) they need none. The loop itself says what is being asked for (`CandidateRequestCore.activity`),
which the wakes and the syncs both report from. A VAPID key stored by an old `mobile` build is not cleaned up: none was released, and those installs start
over anyway, as migrations 8 and 9 changed. The gateway answers late through `InboundHandleResult.Later`. The public-address check needs OkHttp, since
Java's HTTP client doesn't show the address it connects to, so the desktop uses it too. A relay takes its Firebase
key from its settings since 2026-12-23 (§2.4).

### - [x] Phase 3: the phone (D14–D17, U1)

Standards: `frontend/background-work.md`, `frontend/state.md`, `global/release-build.md`. Files:
`composeApp/src/androidMain/kotlin/org/yapyap/` `BackgroundRunner.kt`, `AndroidBackgroundPlatform.kt`,
`PushWakeWorker.kt`, `SyncWorker.kt`, `LingerWorker.kt`, `NodeService.kt`; the FCM service in `androidApp/src/play`.

1. `minSdk` 31 in `gradle/libs.versions.toml`. Remove code that exists only for older versions.
2. `onPushWake()` always schedules the expedited job and no longer starts `NodeService`. Drop the `waking` flag that
   swallowed wakes. A job not yet started is replaced; a running one gets its timer reset.
3. Keep `NetworkType.CONNECTED` and `RUN_AS_NON_EXPEDITED_WORK_REQUEST`. The job must be safe to run twice.
4. The core reports what the timer needs, in a small runtime type the GUI may use: the time of the last meaningful
   packet, whether a sync is running or waiting for its first attempt, and whether a wake is owed.
5. `BackgroundRunner` applies §3.2 to wakes, the periodic sync and leaving the app. The times go into one config object.
6. Handle `onDeletedMessages` as a wake.
7. `NodeService` stays for calls and the always-on mode, and never shows "Getting new messages".

**Trap:** a sync is first asked after `syncGracePeriod` (60 s), so a waiting sync has to hold the timer.

**Tests that must exist** (`BackgroundRunnerTest`): two wakes while a job is queued; a reset by a message but not by a
ping; no link for 3 minutes; a waiting sync; a ringing call; a wake during an active call.

**Done when:** the checks pass and a wake on an emulator syncs with no notification but the message's. Then the owner
can start the real-phone runs.

**As built:** the core's report is `NodeActivity` (`runtime.activity`), folded in the router's `PresenceService`:
`UserTraffic` holds the time of the last message, file or call packet, `MessagePullProcessor.active` the syncs,
`OutboxProcessor.awaitingFirstAck` and `DefaultPushWakes.busy` the wakes. A message just sent holds the phone until its
ACK or `relayBackupAfter`, since only then does its wake become owed and do relays get copies. A sync or a wake that waits for its next attempt, because nobody reachable could help,
doesn't hold the phone. Of the repeated call presence only a change counts, or a call in a room this phone hasn't joined
would keep it up. `IdleTimer` applies §3.2, with `IdleTimes` as its config: a change in what holds the node open starts
the 30 seconds again, but only traffic, a link or a wake starts the 3 minutes again. An active call needs no job, since
`NodeService` runs through it. In the always-on mode a wake still starts the service.

### - [x] Phase 4: read state (D20, D22–D26, U8, U9)

Standards: `backend/persistence.md`, `backend/migrations.md`, `protocol/envelope.md`, `frontend/gui-boundary.md`.

1. **First, on its own:** mark a room read only when it is open, the window is focused and the view is at the bottom.
   The places are `MainShell`'s `LaunchedEffect` that calls `store.markRead`, and `MessagePane`'s `onFollowed`. Phase 5
   adds "the user is active".
2. One orchestrator-owned table: the read tips per room. Add it to the ownership table in `docs/guide.md` §4.
3. `MessagingService`: mark a room read (it reads `findRoomFrontier` itself), and expose unread per room and the first
   unread message. The unread query also takes a position from the caller, so the phone can ask what is unread and not
   yet alerted. These replace `lastReadAt` in `ReadStateStore`, `RoomsController` and `ChatRows.firstUnreadId`,
   and `UiPreferences.lastReadAt` goes.
4. The unread walk goes down from the room's tips and leaves out everything the read tips descend to. Bound it as
   `DeliveryTracker` does. When the bound is hit, call the rest unread.
5. `MessagePayloadFamily.READ_STATE(4)` with its codec and bounds, sent as `sendSpaceOffer` is: untagged, to the own
   account, with relay copies. Refuse it from any other account.
6. On receipt, merge, then request unknown tips with `requestFrontierSync`, own account as a candidate.
7. The starting points of §4.1, once each: at the upgrade, on joining a room, on a new device.
8. The core exposes the rooms that miss messages, read from `pending_syncs`; no new stored state and no flag on
   `RoomMessageWindow`. `ChatView` shows the line and times it (§4.3).
9. The alerted position per room goes into `UiPreferences` in place of `lastReadAt`. It needs no starting point: the
   upgrade counts everything held as read, and a room keeps a position only while it has unread messages. Make sure it is written before the node stops. Clear a room's notification when it is read elsewhere.

**Tests that must exist:** a late message with an old timestamp is unread; merging in either order gives the same
result; an unknown tip; concurrent branches; read state from another account is refused; an upgrade raises no alerts;
the first message of a new DM is unread; a notification swiped away does not return with the next wake; an older hole does
not list its room as missing messages.

**Done when:** reading on one desktop clears the unread mark on another, also through a relay with the first one off.

**As built:** `orchestrator/read/`: `ReadTracker` counts and sends, `ReadPositions` is the only writer, `UnreadWalk`
walks. Two tables, `read_positions` (does this device know the baseline) and `read_tips` (tips, partial tips and holes).
A position from another device is stored at once and counted later, so the router waits for nothing. Read state travels
untagged in the outbox, which counts as no user traffic, or it would keep a phone awake. A linked send
carries a relay copy too, made when its ACK stays out. Going away sends to every device that was not linked. At a stop,
once every service has sent its last, the router gives relays what nobody confirmed and waits for one to confirm it
(`closingHandOverBudget`). A wake's notification and a friend request's have separate kinds, so reading a DM doesn't take the request back.

### - [x] Phase 5: away and handover (D18–D21, D27–D29, U2, U3)

1. Idle and lock detection per platform behind one common interface (§5.1). `jna` and `dbus-java` are already
   dependencies. The fallback is input inside YapYap.
2. `SystemEnvelopeKind.OWN_DEVICE_STATE` with its codec: active or not, and the rooms whose ringing call was declined.
   Send it on a change and when an own device links. Accept it only from the own account.
3. `DefaultCallService.decline` tells the other devices. A decline for an unknown call is kept for `callRingWindow`:
   today `declined.retainAll(calls.keys)` drops it.
4. The handover (§5.3). `runtime.push` takes the messages the notifier found worth an alert, and whether the user is
   active. The core checks the setting, other active desktops, what has been read and "once per run", then files
   entries for the own phones.
5. The phone's alert rule (§3.3).
6. Send read state when going away and when quitting; on quitting only within the existing shutdown time.
7. The settings of §6, with strings in the resources: two in `OrchestratorConfig` (with the new choice type), the rest
   in
   `UiPreferences`.

**Tests that must exist:** walkthroughs 3–6, 8 and 9; no `OWN_DEVICE_STATE` to another account; a desktop whose link
closed no longer counts as active once `ownDeviceGrace` is over; muted rooms are not handed over; a message is handed over once;
each option of "Notify my phone".

**Done when:** those pass, and the owner has seen away detection on GNOME, KDE and Windows. The second half is still open.

**As built:** `routing/own/OwnDeviceService` (`Router.ownDevices`) carries `OWN_DEVICE_STATE`;
`orchestrator/push/PhoneHandover` decides; `Push.wakePhones` files the wakes. At a stop the handover comes
first and the router's stop waits for the providers' answers within `closingHandOverBudget`. The notifier passes on every
new message of a room that may notify, whatever has focus and even with desktop notifications off. Messages alerted in
an earlier run are not passed again. "Declined" covers a call just left too, and only the device it was declined on says
so. In the app, `InputMonitor` is the interface of §5.1 and the session's `watched` (focus and not away) decides what
counts as seen; `phoneHoldsBack` is §3.3's rule and `MissingMessagesNotifier` its last point. A phone counts as woken
until the app is opened or that run ends; in the always-on mode, until the node is idle again. The missing-messages
notice keeps quiet under the same rule. "Not on the lock screen" replaces the text of a message that comes while the
phone is locked or its screen is off.

### - [ ] Phase 6: finish (D7, D9, D10)

Steps 1 and 3 are done (2026-12-23); 2 and 4 wait for the owner's tests.

1. The accounts nobody can wake, as a `StateFlow` on `runtime.push` read from the wakes already waiting, and the line in
   DMs. **As built:** `DefaultPushWakes.unwakeableAccounts`, up through `Push` to `PushService`; a provider that took
   a push without the phone showing up counts as able to wake it, since the phone may just be off. The line stays while a
   provider is asked, so that it does not blink with every message.
2. The setup's "join this project" flow, only after the owner's test with two Firebase projects.
3. The remaining docs: `docs/guide.md` §4 and §6–§8, `docs/modules/gui-api.md`, `docs/modules/gui/05-settings.md`, the standards
   `delivery.md`, `design-constraints.md` and `background-work.md`, `.maister/docs/project/*`, and `plan.md`.
4. The full [real-phone matrix](#real-phone-matrix), then the starting values are set from it.

---

## What needs real devices

| Test                                                                               | If it fails                                                                      |
|------------------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| One Firebase project's key sending for another project (needs two projects, owner) | Providers of one project share a key                                             |
| An expedited job lasting a whole wake, in Doze and on cellular                     | Done 2026-12-25 (D14): the foreground service runs too; check that it is enough  |
| Android's quota for expedited jobs started by UnifiedPush                          | A separate mode for UnifiedPush phones (D14), for example the foreground service |
| The 30 s idle timer on a slow mobile Tor connection                                | Raise it                                                                         |
| Away detection on GNOME, KDE and Windows                                           | Input inside YapYap only                                                         |

### Firebase setup, for a provider's owner

1. In the Firebase console create a project and add an Android app with package `org.yapyap` (and `org.yapyap.debug` if
   debug builds should get pushes; whether an entry can carry both application IDs is open).
2. Take the four public identifiers from its `google-services.json`. They go on the chain.
3. Project settings → Service accounts → Generate new private key. This file is the secret. It never leaves the
   provider once entered, so move it only over a channel you trust.
4. Enter both in the desktop's Settings → Services, the Home Assistant add-on's options, or a relay's `services.toml`
   (§2.4).

### Real-phone matrix

Owner-led. Use the release APKs and note the model and OS. Per run: `adb logcat -G 16M`, unplug (a phone on USB power
never dozes), screen off, 15 minutes still for deep idle, send, wait, then dump:

`adb logcat -d -v time -v year -v UTC -b main -b events -s YapYapPush YapYap notification_enqueue device_idle am_proc_start > <case>.log`

Keep the sender's, provider's and desktop's `yapyap.log` (UTC). Points to time: `MESSAGE_APPENDED` or `CALL_JOINED`
(sent), `PUSH_WAKE_SENT` (provider, then sender with the answer), the `YapYapPush` line (woken), `MESSAGE_INGESTED` or
`CALL_PRESENCE_RECEIVED`, `notification_enqueue` (alerted). Within one device the times are exact; across devices they
rest on network time.

When no wake comes: `PHONE_HANDOVER` in the desktop's log says when the user went away or came back and whether messages
were handed over. `PUSH_WAKE_WANTED` in the sender's (the desktop's after a handover) says a phone is to be woken and how
many providers there are and can be reached; `PUSH_WAKE_DROPPED` there says why no push was wanted, and
in the provider's why it declined, `PUSH_WAKE_FAILED` in the sender's
that a provider declined or didn't take it, and `PUSH_TARGET_PUBLISHED` in the phone's when its target was set or cleared.

| Case                                                   | Phone and path    | Wake → ingested   | Wake → alert | End to end |
|--------------------------------------------------------|-------------------|-------------------|--------------|------------|
| Message, Wi-Fi, deep idle                              | Xiaomi, FCM       | 11 s, 9 s         | 12 s, 10 s   | —          |
| Message, cellular, deep idle                           | Xiaomi, FCM       | —                 | —            | —          |
| Call, deep idle                                        | Xiaomi, FCM       | —                 | —            | —          |
| Best provider broken, second one works                 | Xiaomi, FCM       | —                 | —            | —          |
| Message, deep idle, with and without battery exemption | GrapheneOS, ntfy  | —                 | —            | —          |
| Message, deep idle                                     | GrapheneOS, Sunup | —                 | —            | —          |
| Call, deep idle                                        | GrapheneOS, ntfy  | —                 | —            | —          |
| Desktop on, user leaves with an unread message         | any               | —                 | —            | —          |
| Message read on the PC, then a periodic sync           | any               | no alert expected | —            | —          |

Also record: Xiaomi with Autostart off and on, and after a swipe from recents (a force stop drops wakes); FCM priority
over a day (delivered against sent), which matters more now that quiet wakes are possible; and battery over a night in
the push mode against always on, sharing [`plan.md`](plan.md)'s Phase J nights.

### Stage 2, undecided

A sealed message inside the push would let the phone alert without waiting for Tor. `PushWake.sealedPayload` is reserved
and unused. About 3 KB would fit. It costs a second way for messages to arrive on the phone, and the push service would
see sizes. iOS would need it. The owner decides from the matrix.

### iOS

Later, on a Mac. Apple ties push keys to the developer account that signed the app, so for an official build only its
publisher could run a provider. `PushTarget` can gain an APNs kind. Until then another app alerts the user
([§2.2](#22-unifiedpush)).

---

## What the redesign started from

P0–P9, on `mobile` at `ad67682a`. It worked in tests and on emulators; no wake had reached a real phone.

| Part                                                                              | Fate                                  |
|-----------------------------------------------------------------------------------|---------------------------------------|
| `SetDeviceServices`, `SetPushTarget`, their fold, tables and read views           | kept, shapes change (§2)              |
| `DefaultFcmClient`, `DefaultWebPushClient`                                        | kept, without VAPID and the marker    |
| `PushGatewayService`                                                              | kept, answers with ACK or NACK (§1.4) |
| `PushWakeDispatcher`, `WakeCoalescer` on the sender                               | replaced by the wake strategy (§1.3)  |
| `runtime.push`, the gateway pane, the phone's push rows                           | kept, adjusted                        |
| `PushGatewayBootstrap`'s import, `push-gateway-import.toml`                       | removed                               |
| `play` and `foss` flavors, `AndroidPushManager`, the FCM and UnifiedPush services | kept                                  |
| `BackgroundRunner`, `NodeService`, `PushWakeWorker`                               | wake handling replaced (§3)           |

The review's findings that led here: no wake lock during a wake window; a failed wake never retried; a dead link
suppressing wakes for up to 2 minutes; a wake swallowed while a job was queued; one provider chosen once, with no
replacement; message or call visible to Google; UnifiedPush posts showing the sender's address.

---

## Spike Findings (P0, 2026-12-18)

**Setup.** Throwaway code in a detached git worktree outside the repository (deleted afterwards; nothing committed):
a `SpikeApplication` subclass, an FCM service, a UnifiedPush `PushService`, three wake services (`shortService`,
`dataSync`, `specialUse`), an expedited worker and an adb control receiver. Two JVM scripts used only the Java 25
standard library: FCM HTTP v1 (an RS256 assertion exchanged at `token_uri`) and RFC 8291 `aes128gcm` plus RFC 8292
ES256 VAPID. Owner's throwaway Firebase project `yapyap-push` (Android app `org.yapyap`). Libraries
`firebase-messaging` 26.0.3 and `org.unifiedpush.android:connector` 3.3.6. Distributors from F-Droid: ntfy 1.25.2
and Sunup 1.3.3 (Mozilla autopush), both battery-exempt as their own setup asks. AVDs `yapyap_phone` (API 36 Google APIs
x86_64, Play services 25.26.35) and `push_api31` (API 31 Google APIs x86_64, Play services 22.50.14). **YapYap was
never battery-exempt** and its background mode was `PERIODIC`. A "cold" run means the process was gone (`am kill` of an
idle process: no stopped state). Latencies are host send to callback, corrected for the emulator clock
(−1264 ms on API 36, −775 ms on API 31).

### FCM (questions in step 2)

| Question | Answer (evidence) |
|---|---|
| Runtime init without `google-services.json` | Works. `FirebaseInitProvider` is removed with `tools:node="remove"`; the merged manifest has no provider and the APK has no `google_app_id`. `FirebaseApp.initializeApp(context, FirebaseOptions)` from a cached JSON in `noBackupFilesDir`, in `Application.onCreate()`, takes 10–19 ms. With no cached config the app runs and Firebase is simply not initialized. `onNewToken` fired for `[DEFAULT]` 2.6 s after the first init (token 142 chars); later `getToken` is served from cache in 0–2 ms. Same on API 31. |
| HIGH data-only v1 send | Works: OAuth2 exchange about 200 ms, send 140–170 ms (`200 OK`). Delivered with `priority=HIGH`, `originalPriority=HIGH`. Host send to `onMessageReceived`: about 170 ms warm, 450–480 ms cold, about 460 ms cold in deep Doze with the screen off (API 31 and 36). A NORMAL message in deep Doze was held until Doze ended (about 21 s in the test). |
| Cold start | No crash and no `IllegalStateException`. Process start to `onCreate` is 170–250 ms, Firebase init 10–19 ms, and `onMessageReceived` runs 210–290 ms after process start. |
| FGS start from `onMessageReceived` (no battery exemption) | `specialUse`, `dataSync` and `shortService` were all accepted on API 36: screen on, deep Doze with the screen off, and the `rare` and `restricted` standby buckets. On API 31 all were accepted with the screen on and in deep Doze. Control: the same start from a plain broadcast threw `ForegroundServiceStartNotAllowedException` on both APIs. A process in the foreground service has network in Doze (Tor published its onion). |
| `shortService` vs `specialUse` | **`specialUse` (the existing `NodeService`), settled.** `shortService` exists only from API 34 (minSdk is 28) and gets `onTimeout` after about 3 min, and it gains nothing because `specialUse` starts under the same exemption. `dataSync` has a 6 h per 24 h budget from API 35 and does not describe a node. |
| Switching projects at runtime | **Restart the process.** Calling `delete()` and then `initializeApp` with a project not yet used in that process works (a dummy project's token fails cleanly with `IOException: FCM Registration failed!`). Switching back to a project already initialized in that process fails with `IllegalStateException: There are multiple DataStores active for the same file: …/FirebaseHeartBeat…`, because the heartbeat DataStore outlives `delete()`. Delivery to the old token still works. Across process restarts, real then dummy then real works, returns the same token, and messages arrive. |
| Force-stopped app | FCM accepts the message, but GMS logs `broadcast intent callback: result=CANCELLED` and the app is not started. The message is **not** redelivered at the next launch. A push cannot wake a force-stopped app (check MIUI swipe-kill in P9). |

### UnifiedPush (questions in step 3)

| Question | Answer (evidence) |
|---|---|
| Connector 3.3.6 API | `MessagingReceiver` is **deprecated**. The app extends `PushService` (non-exported, action `org.unifiedpush.android.connector.PUSH_EVENT`) and the library's own exported receiver forwards events to it. The connector generates the WebPush keys (`PushEndpoint.pubKeySet`: `p256dh` as 87 base64url chars, `auth` as 22) and decrypts RFC 8291 itself (Tink). The `vapid` argument of `register` is the 87-char base64url uncompressed P-256 point. The library ships `RaiseToForegroundService`, which a distributor binds to lift the app to foreground for 5 s. |
| ntfy with `vapid = null` | Works. The endpoint `https://ntfy.sh/up…?up=1` arrived about 15 ms after `register`. The JVM `aes128gcm` POST got `200`, with `decrypted=true` on the device. Delivery took about 500 ms warm and 730–800 ms cold, of which the POST round trip is about 440 ms. |
| Sunup `VAPID_REQUIRED` | **Not observed.** With `vapid = null` Sunup registers and returns an autopush `wpush/v1` endpoint that accepts an unauthenticated POST (`201`). With a VAPID key it returns a `wpush/v2` endpoint: a POST without VAPID gets `401`, errno 109 "Missing VAPID public key", and an ES256 `Authorization: vapid t=…, k=…` gets `201` and is delivered. A superseded `v1` endpoint still delivered after the re-registration. |
| FGS start from `PushService.onMessage` (no battery exemption, cold) | **API 36: allowed** for both ntfy and Sunup, screen on and in deep Doze. Allow code `PROC_STATE_FGS`: the distributor, itself running a foreground service, had bound `RaiseToForegroundService` (service client `io.heckel.ntfy` or `org.unifiedpush.distributor.sunup`). **API 31: refused** (`ForegroundServiceStartNotAllowedException`). ntfy did not bind the raise service and the process stayed cached (state 19). |
| Expedited work from `onMessage` | Enqueued without an exception and started 9–19 ms later (API 36 and 31). **In deep Doze it needs a network constraint.** Without one the uid was `blocked=DOZE\|APP_BACKGROUND, effective=DOZE`: Tor bootstrapped inside the distributor's 5 s raise window, then never published (two runs, 18 s and 45 s holds). With `setRequiredNetworkType(CONNECTED)` it showed `effective=NONE` and reached Online at +6.7 s. WorkManager reruns an interrupted request, so the worker must be idempotent. |
| Distributor not battery-exempt | On the emulator, ntfy (not exempt) in forced deep Doze still delivered at once, because its own foreground service keeps the socket. Real phones are for P9. |

### Wake to sync timings (emulator, Tor state cached, from the wake callback)

These are the spike's. Tor has started while the database opens since 2026-12-28; current times are in
[`startup.md`](../startup.md#times).

| Run | Node `Running` | Tor 100% | Onion descriptor up | Online (self-dial) | Message ingested |
|---|---|---|---|---|---|
| FCM, specialUse, screen on | 1.35 s | 3.07 s | 5.96 s | > 11.4 s (hold ended) | — |
| FCM, specialUse, screen on | 1.38 s | 2.62 s | 4.83 s | 8.51 s | — |
| FCM, specialUse, deep Doze | 1.33 s | 2.58 s | 4.76 s | 8.47 s | — |
| ntfy, expedited work, screen on | 1.34 s | 2.62 s | 4.69 s | 7.0 s | — |
| ntfy, specialUse, deep Doze | 1.35 s | 3.03 s | — | 15.8 s | — |
| Sunup, specialUse, deep Doze | 1.41 s | 2.62 s | 4.78 s | 7.52 s | — |
| ntfy, work + `CONNECTED`, deep Doze | 1.31 s | 2.53 s | 4.79 s | 6.65 s | — |
| **End to end**: FCM, screen on, peer sent while offline | 1.39 s | 3.08 s | 4.83 s | — | **6.39 s** |
| **End to end**: FCM, deep Doze, peer sent while offline | 1.34 s | 2.62 s | 4.74 s | — | **4.90 s** |

The end-to-end runs used a second emulator (API 31) as a peer in the same network, with a message request room. The
message arrives when the woken node's own outbound Tor session to the sender connects (+4.6 s in the Doze run) and
the sender's outbox, accelerated by `OUTBOX_ONLINE_DUE_SET`, flushes over it. That does not wait for our own
descriptor. From the sender's tap to ingestion took about 8.5 s, including 1.6 s before the wake was sent.

Also from the spike: the UnifiedPush receiver is a `PushService`, since `MessagingReceiver` is deprecated; a change of
Firebase project needs a process restart; and WorkManager may rerun an interrupted job, so the worker is idempotent.

The spike chose the foreground service for wakes. This design first used the expedited job alone, because it needs no
notification; since 2026-12-25 it uses both (D14). The spike measured that job only on UnifiedPush wakes, which is why it is in
[What needs real devices](#what-needs-real-devices).

## Sources

- [FCM HTTP v1, including sending to another project](https://firebase.google.com/docs/cloud-messaging/send/v1-api)
- [FCM Android priority](https://firebase.google.com/docs/cloud-messaging/android/message-priority)
- [Registration tokens and installation IDs](https://firebase.google.com/docs/cloud-messaging/migrate/tokens-to-fids)
- [Android foreground service start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [APNs token auth](https://developer.apple.com/documentation/usernotifications/establishing-a-token-based-connection-to-apns)
- [UnifiedPush server specification](https://unifiedpush.org/developers/spec/server/)
- [RFC 8291, Web Push encryption](https://datatracker.ietf.org/doc/html/rfc8291)
