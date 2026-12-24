# YapYap docs

Start with [`guide.md`](guide.md): what YapYap is, its layers and the rules new code follows.

| You want to…                                  | Look in                                                                |
|-----------------------------------------------|------------------------------------------------------------------------|
| understand or change something that is built   | the module docs below                                                  |
| see it drawn                                  | [`diagrams/`](diagrams/README.md)                                      |
| build something that needs a design first      | [`greenfield/`](greenfield/README.md)                                  |
| build something that fits what is there       | [`brownfield/`](brownfield/README.md)                                  |
| know why something is not planned             | [`parked/`](parked/README.md)                                          |
| know how a decision came about                | [`history/`](history/README.md)                                        |

Coding standards are in [`.maister/docs`](../.maister/docs/INDEX.md).

## Greenfield or brownfield

Think of a puzzle. A greenfield feature is a new piece, attached on one side perhaps. A brownfield one fits a hole whose
edges are already there on three or four sides.

**A feature is greenfield if it needs a new rule that other devices must follow, or a new way for the app to run.**
It gets an iterative design before any code. If the interfaces around it exist, it is brownfield: a table row says
enough to start. A brownfield item that turns out to need such a rule moves to greenfield.

## Module docs

| Module                         | Doc                                                                                                                     |
|--------------------------------|-------------------------------------------------------------------------------------------------------------------------|
| Tor and WebRTC links           | [`transport.md`](transport.md), [`webrtc-health.md`](webrtc-health.md)                                                  |
| Router                         | [`router.md`](router.md)                                                                                                |
| Envelope                       | [`envelope-redesign.md`](envelope-redesign.md)                                                                          |
| Encryption                     | [`e2ee.md`](e2ee.md)                                                                                                    |
| Message format and storage     | [`message-storage.md`](message-storage.md)                                                                              |
| Accounts, devices, onboarding  | [`global events.md`](global%20events.md)                                                                                |
| Rooms and membership           | [`room events.md`](room%20events.md)                                                                                    |
| Spaces, profiles, reactions    | [`spaces/spaces.md`](spaces/spaces.md)                                                                                  |
| Friends and DMs                | [`friends/friends.md`](friends/friends.md)                                                                              |
| Files                          | [`file/design.md`](file/design.md), [`file/gui-surface.md`](file/gui-surface.md)                                        |
| Calls, camera, screen share    | [`av/design.md`](av/design.md)                                                                                          |
| Push and read state            | [`mobile/push-notifications.md`](mobile/push-notifications.md)                                                          |
| Mobile                         | [`mobile/plan.md`](mobile/plan.md)                                                                                      |
| Headless relay                 | [`headless/plan.md`](headless/plan.md)                                                                                  |
| Updates and network settings   | [`updates.md`](updates.md)                                                                                              |
| GUI                            | [`gui/README.md`](gui/README.md); what it may call: [`gui-api.md`](gui-api.md)                                          |

A module doc says how the module is meant to work, how it was built where that differs, and its known issues.

These files are to move into `modules/`, with every code comment that cites them updated in the same change. Until
then the finished [`av`](av/plan.md), [`gui`](gui/07-implementation-plan.md) and [`spaces`](spaces/plan.md) plans stay
beside their modules, because code cites them or their neighbours.

## Rules

- A change that moves a rule or a mechanism updates its doc in the same change.
- Unfinished work is listed once, in greenfield or brownfield. Other docs link there.
- When a feature lands, its design becomes a module doc and its plan moves to `history/`.
- Nothing in `history/` describes the current code. Don't update it.
