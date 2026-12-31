## Release Builds

The release builds' code shrinking: R8 on Android's release build (`androidApp`), ProGuard on the desktop's
(`composeApp`, re-enabled 2026-12-18), and what each of Android's flavors may carry. This file derives from the mobile
plan's Phase 9 (docs/modules/mobile/plan.md) and push P6 (docs/modules/mobile/push-notifications.md).

### A class loaded by name gets a keep rule, with its reason

Code that a library loads by name (a JCA provider's algorithm classes, a method reached by reflection) gets a keep
rule in the release build's shrinker rules (`androidApp/proguard-rules.pro` on Android,
`composeApp/proguard-rules.pro` on the desktop), with a comment saying what loads it and what fails without it. The
shrinker cannot see a load by name: it strips the class, and the release build fails at run time while the debug build
works. Most libraries ship consumer rules for their own reflection, so a rule is added only for a load they leave
uncovered, shown by a failure or by reading the library; when its loads cannot be listed, the rule keeps the library's
package rather than guessed classes.

Seen: without BouncyCastle's rule a release build failed setup with "no such algorithm: Ed25519 for provider BC". On the
desktop, ProGuard rewrote classes in signed jars but copied their signatures, so all cryptography failed until the
signature files were dropped, and its optimizer broke `okio.Okio__OkioKt.buffer`, which stays unoptimized.

Source: mobile/plan.md, Phase 9 Outcome.

### A dependency reached by name is checked on a release build

A change that adds or upgrades a dependency reached by name (a crypto provider, a library called through reflection),
or starts using another of its algorithms, is run on a release build before it is done, not only on a debug build:
the debug build keeps every class, so only the shrunk build shows a missing one. To read the stack trace while finding
the class, use the build's mapping file, or `-dontobfuscate` in a local build that is never committed. On the desktop,
check the built app image directly instead of installing an RPM each time:
`./gradlew :composeApp:createReleaseDistributable`, then
`composeApp/build/compose/binaries/main-release/app/YapYap/bin/YapYap --data-dir=<tmp> --keyring-ns=<tmp>`
(the RPM packages that same app image).

Seen: the Ed25519 failure showed only on the release APK.

Source: mobile/plan.md, Phase 9 Outcome.

### The foss flavor carries no Google services

`:androidApp`'s `foss` flavor is for devices without Google Play services and for F-Droid, so nothing of Google's
services reaches its APK, from `:androidApp` or any library under it. A dependency that needs Play services (Firebase,
`com.google.android.gms`) is declared `playImplementation` in `:androidApp` and nowhere else: never in `:composeApp` or
`:core`, which have no flavors and so reach both APKs. `:androidApp:checkFossDependencies`, wired into `check` and run by
`android.yml` and `android-release.yml`, walks the resolved graph of `fossReleaseRuntimeClasspath` and fails on any
`com.google.firebase`, `com.google.android.gms` or `com.google.android.datatransport` module. That way a library that
pulls Play services in transitively fails the build, not F-Droid's scan or a de-Googled phone. A Google-made library
that is not a Google service (Tink, ZXing) is fine in both flavors.

Who updates an APK is not the flavor's question: both flavors of a GitHub release update themselves, and a store's build
(`-PupdateCheck=false`) of either does not (docs/modules/updates.md §4.5).

Source: owner decision, 2026-12-20; mobile/push-notifications.md, Settled Decision 6 and Phase P6 Status.
