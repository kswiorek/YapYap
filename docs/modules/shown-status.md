# Shown status: online, away and offline

**Status: built (2026-12-29).** Issues
[#65](https://github.com/kswiorek/YapYap/issues/65) (a status the user sets) and
[#47](https://github.com/kswiorek/YapYap/issues/47) (a phone woken by a push shows its owner as online).

"This device can be reached" and "this person is here" become two things. The router keeps the first for itself and uses
it as before. Only the second is shown, and each device says it about itself.

This is information for other users, not a protection: somebody with a modified client can still see that a device is
reachable.

## 1. What the user gets

A status to choose, the same on all their devices:

| Chosen               | What others see                                                              |
|----------------------|------------------------------------------------------------------------------|
| **Online** (default) | Online, away or offline, by how the devices are used (§2)                    |
| **Away**             | Away while any of the devices would show online or away, otherwise offline   |
| **Offline**          | Offline, whatever the devices do                                             |

- Only choosing Online ends a chosen Away or Offline.
- A status changes no notification. That is *Do not disturb*, a setting of each device ([`gui/05-settings.md`](gui/05-settings.md) §3.2).
- Others cannot tell a chosen status from an automatic one.
- Typing, messages and calls are still seen by those who get them.

## 2. What a device says

Every device reports one fact to the core, its `DeviceUse`. How it finds out differs, what it reports does not:

| `DeviceUse`  | Desktop                                         | Phone                                                      |
|--------------|-------------------------------------------------|------------------------------------------------------------|
| `IN_USE`     | Somebody uses the computer, whatever the window | The app is on screen                                       |
| `IDLE`       | No input for "Away after"                       | Never                                                      |
| `LOCKED`     | The screen is locked, if that counts as away    | Never                                                      |
| `BACKGROUND` | Never                                           | Not on screen: a push wake, a sync, the always-on mode     |

From that, a device says to all others, the first row that applies:

| Condition                                    | It says                    |
|----------------------------------------------|----------------------------|
| Offline is chosen                            | Offline                    |
| In a call, or `IN_USE`                       | Online; Away if chosen     |
| `IDLE` or `LOCKED`                           | Away                       |
| `BACKGROUND`, or nothing was reported yet    | Offline                    |

- **"Away after" and "Locking the screen counts as away" are the ones the phone handover uses**
  ([push-notifications.md](mobile/push-notifications.md) §5.1). Away then means that nobody is at the PC, which
  is also when messages go to the phone. The app promises no notification: the user may have chosen Away, have no phone,
  or have the handover off.
- **A phone that leaves the screen** keeps what it said for `statusLeaveDelay` (1 minute), so that switching apps does not
  show. If the node stops earlier, its log-off counts at once.
- **Nothing is said before the chosen status is read** from the database at start.

## 3. The chosen status

A new `AccountSetting` in the self room ([self-room.md](self-room.md) §3): `ChosenStatus`, kind 7, one byte,
with a key of its own. Online is the setting taken back (`isSet` is false). A value this version does not know is read as
`Unknown`, so that it does not make the event invalid.

Automatic changes never go into the self room, since every write there is kept forever.

It is the first of these settings the core acts on: a push wake may run without a window, so the GUI cannot apply it.

## 4. On the wire

`SHOWN_STATUS`, a new SYSTEM packet (kind 11) with one byte: online, away or offline.

- **Who gets it:** all other user devices, the account's own among them, over open links only: when the value changes, and
  whenever a link comes up, or goes while another stays.
- It asks for no ACK and gets no relay copy.
- "Offline" is one value, whether it was chosen or the app is only not open.

It does not replace `OWN_DEVICE_STATE`:

| Packet             | Goes to                   | Says                                             | Decides                    |
|--------------------|---------------------------|--------------------------------------------------|----------------------------|
| `OWN_DEVICE_STATE` | the account's own devices | the user is active here, calls declined here     | whether a phone alerts     |
| `SHOWN_STATUS`     | everyone's devices        | online, away or offline                          | what everyone sees         |

The two may disagree, and rightly. With Offline chosen at the PC, the phone still stays quiet. With "Notify my phone" set
to always, the PC tells the phones that its user is not active, while others see them online.

## 5. What a receiver shows

1. The router keeps the last status each device said. It counts while the device has a link, and for `statusLinkGrace`
   (1 minute) after its last one closed, so that a phone changing networks does not flicker. A log-off ends it at once.
2. An account shows the best of its devices, without relays: online, then away, then offline.
3. A device that is linked and has said nothing for `statusSilenceWait` (10 seconds) runs an older version and counts as
   online, as today. A device without a link that has said nothing does not count.

Links decide, not `PeerAvailabilityRegistry`, which has a device as online until it missed two pings (10 minutes). The
transports notice a device that vanished sooner: Tor after 2 minutes without a keepalive, or 20 seconds after something was
sent to it. So a PC that loses power shows as offline after about 3 minutes at most over Tor, without any more traffic.

**The own account** shows the same as others see: the best of what this device says itself, which the orchestrator adds, and
what the account's other devices said. So a desktop nobody is at shows online while the app is open on the phone. A silent own
device does not count as online (3.): versions before 0.4.3 say nothing to their own account, and one of them would
make it look online for good. It changes no handover: messages still go to the phone while nobody is at a desktop.

## 6. In the code

- **GUI.** Reports `DeviceUse`: from `desktopUse` on a desktop, from the app being on screen on a phone. "Away after" and the
  lock setting move out of `NotificationPrefs` into a group of their own; what the user has set carries over. The user panel
  gets a menu for the status, and `StatusDot` takes the label instead of a `Boolean?`, with `statusIdle` for away.
- **Core.** `DeviceUse` has one input on the runtime and two readers that do not know each other:
    - a new status service applies §2 and hands the result to the router;
    - `PhoneHandover` reads it in place of a `setActive` of its own, and checks that it runs on a desktop. When it wakes a
      phone does not change.
- **Router.** `routing/presence` sends and keeps the statuses. Telling linked devices a state (one sender per device, trying
  again, dropping what was overtaken) is taken out of `OwnDeviceService` and serves both packets. It does not know what a
  state means.
- **Not touched:** sending, retries, links, relays and push wakes. They read `PeerAvailabilityRegistry` directly.

### 6.1 What goes

- **`Presence.onlineAccounts`** becomes `accountStatuses: Flow<Map<AccountId, ShownStatus>>`. Its only reader is
  `DefaultIdentityService`, for the GUI. Keeping both would let a screen take the wrong one and bring #47 back.
- **The "last seen" of an account**: `Presence.accountReach`, `AccountReach` and `AccountAvailability.lastSeen`. No screen
  shows the time. Its only use is to tell `OFFLINE` from `UNKNOWN`, and it would give away background wakes.
- **`AvailabilityLabel.UNKNOWN`** ("Last seen unknown") with it: such an account shows as offline. `AccountView.availability`
  is then a `ShownStatus`: `ONLINE`, `AWAY` or `OFFLINE`, the same type the packet and the setting carry.
- **`identityRefreshInterval`** and the timer that re-read the roster every minute, which was there for "last seen". This
  device's own Tor address, the other thing it picked up, is known before the roster is first read: the router has started
  by then.
- **`PeerAvailabilityRegistry.onlineDevices`** and the timer that kept it current, which only `onlineAccounts` read.
  `isOnline` goes by the time a device was last heard from, as before.

**The last-seen time of a device stays**, in `PeerAvailabilityRegistry` and `device_routes`. The router needs it for the
online state itself, the uptime score, push wakes and looking up stale addresses. The schema does not change.

If the app is ever to show "last seen", that is a new value, taken from the shown status and not from traffic.

## 7. Accepted limits

- Older versions ignore the packet and show the account as online whenever a device of it is reachable.
- An own device on an older version does not say or follow the status, so it shows the account as online until it updates.
- A device that was off while the status was changed may say the old one until its self room has synced.
- A device that loses its power or network shows what it said last until its links are noticed as dead, and
  `statusLinkGrace` more: about 3 minutes.
- Somebody whose device gets no link for longer than that shows as offline, although they may be there.

- The own account shows only what this device says while the account's other devices are of an older version or have no
  link to it, though others may see it online.

## 8. Decisions

| # | Decision                                                                                                       | By     |
|---|----------------------------------------------------------------------------------------------------------------|--------|
| 1 | The shown status is separate from reachability, and is information, not protection                             | Owner  |
| 2 | The chosen status is one for the account, in the self room                                                     | Owner  |
| 3 | Others see automatic away. This replaces the rejected part of D19 in push-notifications.md, and the reason [#38](https://github.com/kswiorek/YapYap/issues/38) was closed | Owner |
| 4 | Away uses the timing of the phone handover                                                                     | Owner  |
| 5 | The handover and the shown status share the fact, not the mechanism                                            | Owner  |
| 6 | One packet for own devices about alerts, one for everyone about the status                                     | Owner  |
| 7 | `onlineAccounts` goes                                                                                          | Owner  |
| 8 | The account's "last seen" goes, with `UNKNOWN` and the timer                                                   | Owner  |
| 9 | A phone in the background counts as offline, not as away                                                       | Agreed |
| 10 | Links decide how long a status counts, not the pings                                                          | Owner  |
| 11 | The own account shows the best of all its devices too (2026-12-29); before, only what the device at hand says | Owner  |

Rejected:

- **The status in the ping.** Older versions refuse a ping with a further field, and pings are 5 minutes apart.
- **One packet for own and other devices.** §4 shows where the two must differ.
- **Letting others read the self room**, or writing the status to the global chain: the first is private, the second is
  kept forever by everyone.
- **Pinging more often, or shorter Tor keepalives**, to notice a lost device sooner: both cost phones battery.
- **A longer time for away than for the handover.** Others would see online while the phone is already being woken.

## 9. Where it is

| Part                                                          | Code                                                    |
|---------------------------------------------------------------|---------------------------------------------------------|
| How the device is used, found out and reported                | `gui/session/InputMonitor.kt`, `YapSession.deviceUse`   |
| What this device says (§2)                                    | `orchestrator/status/OwnStatus`                         |
| Sending, keeping and adding up by account (§4, §5)            | `routing/presence/ShownStatusService`                   |
| Telling linked devices a state, and keeping what they said    | `routing/link/LinkedStateTeller`, `LinkedStates`        |
| The chosen status (§3)                                        | `AccountSetting.ChosenStatus`, `AccountSettingsService` |

**Limits:** `statusLeaveDelay` (orchestrator), `statusLinkGrace` and `statusSilenceWait` (router) are network settings;
`deviceStateRetryDelay` and `deviceStateReorderSpan` serve this packet and `OWN_DEVICE_STATE` alike.

**Checked by** `OwnStatusTest` (the table of §2), `ShownStatusServiceTest` (several devices, a relay, a silent device, an
overtaken packet) and in the [sandbox](testnet.md) `ShownStatusTests`.
