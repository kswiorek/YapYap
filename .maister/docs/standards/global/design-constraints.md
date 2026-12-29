## Design Constraints

The premises every design decision in YapYap is measured against. This file derives from docs/guide.md §1, README.md
(the premise list) and docs/modules/e2ee.md (Security assumptions).

### Correctness, resilience and maintainability win over scale

YapYap is a messenger for a small trusted network (about 20–40 people). Design and code decisions prioritize
correctness, resilience and maintainability over scale; the protocol is optimized for that size, not hyperscale (no prekey bundle server, full re-folds per trigger, simple aggregate
mechanisms acceptable).

Source: guide.md §1.

### No dependent servers; the same core runs on every device

No servers the core depends on: every device runs the Kotlin core as a library; the same core runs headless on optional
always-on nodes (e.g. a Raspberry Pi) acting as relays and availability anchors. Traffic split: text and small images
over Tor with store-and-forward through relays when the recipient is offline; a direct low-latency WebRTC path when both
sides are online; large files and AV over WebRTC peer-to-peer, signaled over Tor. All communications are end-to-end
encrypted, including group chats and file transfers.

Source: guide.md §1.

### Push gateways are optional and run by members

Waking a phone takes a push service the core does not run: Google's FCM, or the server of a UnifiedPush distributor
(ntfy, Sunup and others). That does not break "no dependent servers", because nothing depends on a push: a wake
carries no content, is only a latency optimization, and a lost or refused one is made up by the pull path and the
periodic sync (guide.md §6). There is no YapYap push server either. Any member running an always-on node may make it a
push gateway with a Firebase project; desktops and relays forward UnifiedPush without setup. The service-account key
stays on that node, in its `services.toml`, and the chain carries only public identifiers (`SetDeviceServices`). Gateways that can
reach a phone are interchangeable: a phone publishes where it is woken, never by whom, so no gateway is a single point of
failure. A network may have several, or none. While none that reaches a phone is linked, the sender sees so in the DM and
nothing fails.

The two push paths trade differently, and the user picks (both in the `play` build, UnifiedPush only in `foss`):

- **FCM:** a high-priority wake runs the app even in Doze, on any phone with Play services and no extra app. Google sees
  the wake's timing, the phone's token and which project pushed, not its content, the sender, or whether it was a call.
  It needs a member to run a gateway with a Firebase project, and Google lowers the priority of wakes that lead to no
  notification, so only user-visible content wakes.
- **UnifiedPush:** no Google, for de-Googled phones and F-Droid. It needs a distributor app on the phone, and the
  distributor's server sees the wake's timing and the address of the gateway that posted, never the sender's. A
  distributor that requires a VAPID key is not supported: an endpoint bound to one key takes one gateway only.

Source: docs/modules/mobile/push-notifications.md, Decisions and §2.

### Relay retention and selection premise

Relay peers hold store-and-forward copies so delivery does not need sender and recipient online simultaneously; relay
selection is based on peer uptime to ensure a probability of success; relayed messages are pruned after 2 days or when
they exceed a user-set size limit; headless peers keep the network working when all users are offline.

Source: README.md premises.

### Identity is two-tiered: account and device

Identity is two-tiered: accounts own devices; the identity of all devices and accounts is known to all other peers
(carried on the global chain); all accounts belong to a global room where network events are broadcast. Ratchet sessions
are strictly device-to-device.

Source: README.md premises.
