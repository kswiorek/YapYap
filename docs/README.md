# YapYap docs

Start with [`guide.md`](guide.md): what YapYap is, its layers and the rules new code follows.

| You want to…                                  | Look in |
|-----------------------------------------------|---|
| understand or change something that is built   | [`modules/`](#module-docs), listed below |
| see it drawn                                  | [`diagrams/`](diagrams/README.md) |
| build something that needs a design first      | the [`greenfield`](https://github.com/kswiorek/YapYap/issues?q=is%3Aopen%20label%3Agreenfield) issues; designs are in [`greenfield/`](greenfield/README.md) |
| build something that fits what is there       | the [`brownfield`](https://github.com/kswiorek/YapYap/issues?q=is%3Aopen%20label%3Abrownfield) and [`bug`](https://github.com/kswiorek/YapYap/issues?q=is%3Aopen%20label%3Abug) issues |
| know why something is not planned             | the closed [`parked`](https://github.com/kswiorek/YapYap/issues?q=is%3Aissue%20label%3Aparked) issues |
| know how a decision came about                | [`history/`](history/README.md) |

Coding standards are in [`.maister/docs`](../.maister/docs/INDEX.md).

## Greenfield or brownfield

Think of a puzzle. A greenfield feature is a new piece, attached on one side perhaps. A brownfield one fits a hole whose
edges are already there on three or four sides.

**A feature is greenfield if it needs a new rule that other devices must follow, or a new way for the app to run.**
It gets an iterative design before any code. If the interfaces around it exist, it is brownfield: an issue
says enough to start. A brownfield issue that turns out to need such a rule is relabelled greenfield.

The [board](https://github.com/users/kswiorek/projects/2) holds the order and how far each issue is.

## Module docs

| Module                         | Doc |
|--------------------------------|---|
| Tor and WebRTC links           | [`transport.md`](modules/transport.md), [`webrtc-health.md`](modules/webrtc-health.md) |
| Router                         | [`router.md`](modules/router.md) |
| Starting up, and how long it takes | [`startup.md`](modules/startup.md) |
| Envelope                       | [`envelope-redesign.md`](modules/envelope-redesign.md) |
| Encryption                     | [`e2ee.md`](modules/e2ee.md) |
| Message format and storage     | [`message-storage.md`](modules/message-storage.md) |
| Accounts, devices, onboarding  | [`global events.md`](modules/global%20events.md) |
| Rooms and membership           | [`room events.md`](modules/room%20events.md) |
| Spaces, profiles, reactions    | [`spaces/spaces.md`](modules/spaces/spaces.md) |
| Friends and DMs                | [`friends/friends.md`](modules/friends/friends.md) |
| Notes to self, private settings, archived rooms | [`self-room.md`](modules/self-room.md) |
| Online, away and offline, as others see it | [`shown-status.md`](modules/shown-status.md) |
| Files                          | [`file/design.md`](modules/file/design.md), [`file/gui-surface.md`](modules/file/gui-surface.md) |
| Calls, camera, screen share    | [`av/design.md`](modules/av/design.md) |
| Push and read state            | [`mobile/push-notifications.md`](modules/mobile/push-notifications.md) |
| Mobile                         | [`mobile/plan.md`](modules/mobile/plan.md) |
| Headless relay                 | [`headless/plan.md`](modules/headless/plan.md) |
| Updates and network settings   | [`updates.md`](modules/updates.md) |
| Test network (sandbox)         | [`testnet.md`](modules/testnet.md) |
| GUI                            | [`gui/README.md`](modules/gui/README.md); what it may call: [`gui-api.md`](modules/gui-api.md) |

A module doc says how the module is meant to work, how it was built where that differs, and its known issues. The
plans of `mobile` and `headless` are still open, so they stay with their module.

## Rules

- A change that moves a rule or a mechanism updates its doc in the same change.
- Unfinished work is listed once, as a GitHub issue. Docs link to the issue instead of repeating it.
- An idea that is not planned is an issue labelled `parked`, closed as not planned with the reason.
- When a feature lands, its design moves to `modules/` and its plan moves to `history/`.
- Nothing in `history/` describes the current code. Don't update it.
