## Design Constraints

The premises every design decision in YapYap is measured against. This file derives from docs/guide.md §1, README.md
(the premise list) and docs/e2ee.md (Security assumptions).

### Correctness, resilience and maintainability win over scale

YapYap is a messenger for a small trusted network (about 10–20 users per guide.md; README premises assume roughly
20–40). Design and code decisions prioritize correctness, resilience and maintainability over scale; the protocol is
optimized for ~10–20 peers, not hyperscale (no prekey bundle server, full re-folds per trigger, simple aggregate
mechanisms acceptable).

Sources: docs (guide.md §1; e2ee.md; README.md) · confidence 88.
Evidence:

- guide.md §1: "A messenger for a small trusted network (about 10–20 users). Correctness, resilience and maintainability
  win over scale."
- e2ee.md (Security assumptions): "**Small network** — Protocol optimized for ~10–20 peers, not hyperscale prekey
  distribution."
- README.md (Premise): "The design choices made here rely on the assumption that there are around 20-40 people using the
  network."

### No dependent servers; the same core runs on every device

No servers the core depends on: every device runs the Kotlin core as a library; the same core runs headless on optional
always-on nodes (e.g. a Raspberry Pi) acting as relays and availability anchors. Traffic split: text and small images
over Tor with store-and-forward through relays when the recipient is offline; a direct low-latency WebRTC path when both
sides are online; large files and AV over WebRTC peer-to-peer, signaled over Tor. All communications are end-to-end
encrypted, including group chats and file transfers.

Sources: docs (guide.md §1; README.md) · confidence 90.
Evidence:

- guide.md §1: "No servers it depends on. Every device runs the Kotlin core as a library; the same core runs headless on
  optional always-on nodes (e.g. a Raspberry Pi) that act as relays and availability anchors."
- guide.md §1 (Traffic): "text and small images over Tor, with store-and-forward through relays when the recipient is
  offline; a direct low-latency path over WebRTC when both sides are online; large files and audio/video over WebRTC
  peer-to-peer, signaled over Tor."
- README.md (Premise 13): "All communications are end-to-end encrypted, including group chats and file transfers."

### Push gateways are optional and run by members

Waking a phone takes a push service the core does not run: Google's FCM, or the server of a UnifiedPush distributor
(ntfy, Sunup and others). That does not break "no dependent servers", because nothing depends on a push: a wake
carries no content, is only a latency optimization, and a lost or refused one is made up by the pull path and the
periodic sync (guide.md §6). There is no YapYap push server either. Any member running an always-on node may make it a
push gateway with a Firebase project; desktops and relays forward UnifiedPush without setup. The service-account key
stays in that node's keyring, and the chain carries only public identifiers (`SetDeviceServices`). Gateways that can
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

Sources: docs (docs/mobile/push-notifications.md, Decisions and §2;
guide.md §6–§7) · confidence 88.
Evidence:

- guide.md §6: a wake that reaches nobody "is a latency problem, never a loss".
- push-notifications.md §2.1: "The phone publishes its project, not a provider."
- push-notifications.md §1.5: "The GUI shows one quiet line in that DM"; D9 rejects an error on send.
- push-notifications.md §2.2: VAPID is removed; a gateway posts only to `https` URLs that resolve to a public address.
- guide.md §7: `KeySlot.PushGatewayFcmServiceAccount` is "never in the database, the chain or a log"; a relay's owner
  writes it into that relay's settings file, since it has no form.
- push-notifications.md (Research notes): a service-account key "must stay confidential and never be embedded in or
  distributed to end-user clients"; the four Firebase client fields are public identifiers.
- push-notifications.md (Spike Findings): an FCM high-priority wake started the foreground service in deep Doze
  without a battery exemption; a UnifiedPush wake did on API 36 and was refused on API 31, so every wake runs as
  expedited work with a network constraint.

### Relay retention and selection premise

Relay peers hold store-and-forward copies so delivery does not need sender and recipient online simultaneously; relay
selection is based on peer uptime to ensure a probability of success; relayed messages are pruned after 2 days or when
they exceed a user-set size limit; headless peers keep the network working when all users are offline.

Sources: docs (README.md premises; guide.md §1) · confidence 83.
Evidence:

- README.md (Premises 6–9): messages are simultaneously sent to a number of other peers; relay selection is based on
  peer uptime; a number of headless peers are run; "Relay messages are pruned after 2 days or they exceed a size limit
  set by the user."
- guide.md §1: "store-and-forward through relays when the recipient is offline."

### Identity is two-tiered: account and device

Identity is two-tiered: accounts own devices; the identity of all devices and accounts is known to all other peers
(carried on the global chain); all accounts belong to a global room where network events are broadcast. Ratchet sessions
are strictly device-to-device.

Sources: docs (README.md premises; guide.md §7; db schema.mmd) · confidence 85.
Evidence:

- README.md (Premises 10–12): "The identity of the user is two-tiered: account and device, with devices belonging to
  accounts." / "The identity of all devices and accounts is known to all other peers." / "All accounts belong to a
  global room, where events about the network are broadcast."
- guide.md §7: "Identity lives in the global chain: accounts and devices, each with signing and encryption keys. The
  global fold projects it into `accounts`/`devices`."
- db schema.mmd (CRYPTO_SESSIONS): "peer_device_id FK 'Ratchet state is strictly hardware-to-hardware'."
