# iOS

The core and the app on iPhones. On `master` the iOS target is a shell: `OrchestratorFactory.ios.kt` is a `TODO`, and
files, media and push are missing.

## Why it is greenfield

The platform layer around it is well defined, but iOS does not let a node keep running in the background, so how the app
lives and wakes is new.

## What it attaches to

- `Platform` and its primitives ([`guide.md`](../../guide.md) §5), as Android's.
- Push wakes and gateways ([`push-notifications.md`](../../mobile/push-notifications.md)), built for FCM and UnifiedPush.
- The outline of phases 10–13 in [`mobile/plan.md`](../../mobile/plan.md) §6.

## To decide

1. Apple's push needs a key from one developer account. Who holds it in a network whose gateways are run by members?
2. What can a wake do in the time iOS allows, with Tor starting cold?
3. How do calls ring while the app is not running?
4. How is the app distributed?
5. Do camera and screen share come with it, or after Android's?
