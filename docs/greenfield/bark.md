# iPhone notifications through Bark

**Status: approved 2026-12-25, being built on the `ios` branch.**

[Bark](https://github.com/Finb/Bark) is an iPhone app that shows what is posted to its server. It has its own Apple push
key, so an iPhone can be notified of new messages without a paid Apple account for YapYap. This uses push as it is
([`push-notifications.md`](../modules/mobile/push-notifications.md), "D" numbers below are its decisions) and belongs to the
[iOS app](ios.md).

## What it does and what it cannot

A message waits for an iPhone that is not connected. A desktop or relay of the network posts to the phone's Bark address,
and Bark shows a fixed text, such as **"YapYap: Open to see what's new"**. Tapping it opens YapYap, which connects and
fetches the messages.

- **It cannot wake YapYap.** Apple gives a push only to the app it is addressed to. Nothing is fetched until the user taps.
- **It says neither who wrote nor what,** nor whether it was a call.
- **It needs a desktop or relay that is online** and linked to the sender, as UnifiedPush does.

## Design: a Bark address is a UnifiedPush endpoint

Every desktop and relay already forwards UnifiedPush: it posts a small encrypted body to the `https` address a phone
published, and looks only at the status. Bark takes its whole notification from the address and ignores such a body. So the
phone publishes its Bark address as a UnifiedPush target:

`https://api.day.app/KEY?title=YapYap&body=Open to see what's new&id=yapyap&group=YapYap&isArchive=0&url=yapyap://open`
(encoded)

- **The existing providers work without an update.** No new target kind, packet, client, setting or migration.
- **Nothing in the core is about Bark or iOS:** it has endpoints that only alert. Bark's address is read in the common GUI,
  as the Firebase files are; iOS adds the settings hook and the URL scheme.
- **On the phone:** in Settings, Notifications, the user pastes the address Bark shows. The core sends one trial through the
  WebPush sender the providers use, and publishes the target once Bark's server took it
  (`PushService.registerAlertTarget`). A second button turns it off (`clearPushTarget`).
- **The encryption keys** a UnifiedPush target needs are made for the target and not kept: nobody reads the body, which
  holds only a version.
- **The fixed `id`** makes a new notification replace the last. It needs Bark 1.5.2 and bark-server 2.2.5; older ones stack.
- **Opening:** the `yapyap` URL scheme in `Info.plist` only opens the app and carries nothing, since any app can open it.
- **An unknown key** is answered with 400, which counts as a temporary failure, so providers go on trying it. Harmless.

Checked 2026-12-25: Bark's public server read a request of this shape correctly and refused only its made-up key. The same
day a real key gave notifications on an iPhone.

*Rejected:* a push target kind of its own for Bark. Everybody who sends or forwards would have to update first.

## The one change for senders

A wake is judged by whether the phone shows up (D7): after a minute without it, the next provider is asked, or the only one
pushes a second time (`pushWakeMinPushes`). An Android phone shows up by itself. A Bark phone waits for its user, so
**the same message is posted by each provider linked to the sender, and at least twice, about a minute apart, and each post
alerts again.**

The fix is in `DefaultPushWakes`: for an endpoint that only notifies, one accepted push ends the wake, and the provider is
not doubted for it. The phone marks such an endpoint with a parameter in its address that Bark ignores. Only senders need
this update. Messages from others alert repeatedly until they have it.

## Decisions (approved 2026-12-25)

1. **An exception to D2,** which says that no ordinary user is asked for a key or an account. The iPhone's user installs Bark
   and pastes an address. There is no way around it without a paid Apple account. It stays optional.
2. **An exception to D7** for such endpoints, as above.
3. **It alerts once per new message,** replacing the last notification.

## Who learns what

| Who | Learns |
|---|---|
| The Bark server | The phone's Bark key, that it uses YapYap, when it was notified, and the address of the desktop or relay that posted |
| Apple | That Bark notified this phone, when, and the same fixed text |
| Other members | The phone's Bark address and key, from the chain, as with the other targets. A key lets its holder notify that phone |

Only public `https` servers work, as for every UnifiedPush endpoint, so not one on a home network; the trial refuses
those. Bark can encrypt a notification's text; that is left out, since the text is always the same. Bark's documentation
does not say what its public server keeps.

## Build order

- [x] **1 Code:** the core, the settings and the senders' change, with tests; described in
  [`push-notifications.md` §2.2](../modules/mobile/push-notifications.md#22-unifiedpush).
- [ ] **2 Real phone, in the test network:**
  - [x] a real address is accepted in Settings and published
  - [ ] a wrong key is refused
  - [x] a message with YapYap closed notifies once, with one provider online
  - [ ] the same with two providers online
  - [x] tapping it opens YapYap, which gets the message
  - [ ] a second message replaces the first notification
  - [ ] after turning it off, nothing notifies
