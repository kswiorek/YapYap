# Brownfield

Work that fits what is already there. A row is enough to start; put longer notes in a file beside this one. Remove a row
when it is done.

## Reliability

| Gap | Attaches to | Done when |
|---|---|---|
| A send waiting on a Tor dial ignores a stream the peer opened meanwhile, for up to 60 s (`sessionDialBudget`) | `DefaultTorTransport.dialAndAwait` | the send leaves on the new stream at once |
| Our stream to a peer whose process died stays preferred over its new one, for up to 20 s (`sessionResponseTimeout`) | `DefaultTorTransport.sessionLinkLocked` | a message to a restarted peer does not wait for the timeout |
| After a peer changes network, dials run out their budget on a stale onion address; only "not found" refreshes the lookup | `OutboxProcessor.refreshStaleLookup` | a dial to an online peer that runs out refreshes it too |
| A pending ownership handover of a space is lost on restart | `DefaultSpaceService` (TODO) | decided, and kept or dropped on purpose |
| Onboarding forgets whom it waits for on restart | `DefaultOnboardingProvider` (TODO) | the wait continues after a restart |
| Pushing a file to a large room has no overall limit | `OutgoingAttachments` (TODO) | a limit, or a measurement that none is needed |
| File transfer soak: multi-GB fetches with forced drops, receiver restarts | [`file/design.md`](../modules/file/design.md) §19 | the matrix has run |
| A live Tor and WebRTC test of a space | the opt-in integration tests | the test exists and passes |
| `prepare_runsAtMostMaxConcurrentImportsAtATime` is flaky | `OutgoingAttachmentsTest` (TODO) | its sources differ in content |

The first three were measured in the mobile soaks ([`mobile/plan.md`](../modules/mobile/plan.md), phases A and B).

## Mobile

| Gap | Attaches to | Done when |
|---|---|---|
| Camera and screen share on Android | `AndroidMediaNative` behind `MediaNative`; [`av/design.md`](../modules/av/design.md) §8.2, §13 | a video call with a desktop works both ways |
| "Join this project" when setting up a push gateway | [`push-notifications.md`](../modules/mobile/push-notifications.md) phase 6 | waits for the owner's test with two Firebase projects |

## Desktop

| Gap | Attaches to | Done when |
|---|---|---|
| Keep running in the tray after the window closes | `beginShutdown` in `main.kt`; the handover to phones when quitting | closing hides the window, quitting stops the node |
| Start with the computer | the installers and `main.kt` | a setting on Linux, Windows and macOS |

## Interface

| Gap | Attaches to | Done when |
|---|---|---|
| Custom keybinds | `KeybindsPane`, `ShellShortcut` | a changed key works and is kept |
| Translations | `composeResources/values` | a second language can be picked |
| Accent colour, message display, sidebar width | `AppearancePane` (`Soon`) | each works or its row is gone |
| Typing preview, badges | `ChatPane`, `NotificationsPane` (`Soon`) | each works or its row is gone |
| Custom status text | account metadata, shown in the profile | others see it; each change stays in the chain forever, so no automatic updates |
| Do not disturb, on this device | `MessageNotifier` | notifications stop until it is off |
| Scheduled messages, on this device | `MessagingService.sendMessage`, the inbox's Scheduled tab | sent when due if the app runs, at the next start if not |

## Waiting for a real device or the owner

| Check | Where |
|---|---|
| Real phone: calls, QR, soak, battery, wakes | [`mobile/plan.md`](../modules/mobile/plan.md) phases I–K, [`push-notifications.md`](../modules/mobile/push-notifications.md) |
| Two-node checks of volume, stream viewer, encoder tuning, voice activity | [`av/plan.md`](../history/av/plan.md) 3.14–3.17 |
| Relay on constrained hardware | [`headless/plan.md`](../modules/headless/plan.md) H6, H9 |
| Updates on Windows and arm64 | [`updates.md`](../modules/updates.md) §5–§6 |

## Smaller debts

- `ArchitectureTest`'s `knownDebt` list only shrinks.
- `Guarded.kt`: hand-rolled catch-and-log blocks still to replace.
- E2EE: wiping keys from memory, and a protocol version beyond the session frame ([`e2ee.md`](../modules/e2ee.md), items 7 and 10).
- File transfer extras such as fetching from several holders ([`file/design.md`](../modules/file/design.md) §18).
