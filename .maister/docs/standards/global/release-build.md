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

Sources: docs (mobile/plan.md, Phase 9 Outcome) · androidApp/proguard-rules.pro · composeApp/proguard-rules.pro.
Evidence:

- Without `-keep class org.bouncycastle.jcajce.provider.** { *; }` a release build failed setup with "no such
  algorithm: Ed25519 for provider BC": BouncyCastle's JCA provider loads its algorithm classes by name.
- Desktop ProGuard rewrites classes in signed dependency jars (BouncyCastle, hkdf) while copying their META-INF
  signatures, so the packaged app failed every crypto with a SHA digest error; the ProGuard post-step drops those
  signature files. It also trims the non-target OS/arch native resources from the app jars.
- ProGuard 7.8's optimizer rewrote `okio.Okio__OkioKt.buffer`'s return type without fixing its cast, producing a
  VerifyError on the first buffered Coil read; the desktop rules keep that class unoptimized.
- `Transceivers.kt` reaches libwebrtc's private `nativeGetTransceivers` by reflection; Stream's own consumer rule
  (`-keep class org.webrtc.** { *; }`) keeps it, so the project adds no rule for it.

### A dependency reached by name is checked on a release build

A change that adds or upgrades a dependency reached by name (a crypto provider, a library called through reflection),
or starts using another of its algorithms, is run on a release build before it is done, not only on a debug build:
the debug build keeps every class, so only the shrunk build shows a missing one. To read the stack trace while finding
the class, use the build's mapping file, or `-dontobfuscate` in a local build that is never committed. On the desktop,
check the built app image directly instead of installing an RPM each time:
`./gradlew :composeApp:createReleaseDistributable`, then
`composeApp/build/compose/binaries/main-release/app/YapYap/bin/YapYap --data-dir=<tmp> --keyring-ns=<tmp>`
(the RPM packages that same app image).

Sources: docs (mobile/plan.md, Phase 9 Outcome).
Evidence:

- The Ed25519 failure showed only on the release APK; the debug APK set up the same account without it.

### The foss flavor carries no Google services

`:androidApp`'s `foss` flavor is for devices without Google Play services and for F-Droid, so nothing of Google's
services reaches its APK, from `:androidApp` or any library under it. A dependency that needs Play services (Firebase,
`com.google.android.gms`) is declared `playImplementation` in `:androidApp` and nowhere else: never in `:composeApp` or
`:core`, which have no flavors and so reach both APKs. `:androidApp:checkFossDependencies`, wired into `check` and run by
`android.yml` and `android-release.yml`, walks the resolved graph of `fossReleaseRuntimeClasspath` and fails on any
`com.google.firebase`, `com.google.android.gms` or `com.google.android.datatransport` module. That way a library that
pulls Play services in transitively fails the build, not F-Droid's scan or a de-Googled phone. A Google-made library
that is not a Google service (Tink, ZXing) is fine in both flavors.

Sources: docs (mobile/push-notifications.md, Settled Decision 6 and Phase P6 Status) · androidApp/build.gradle.kts ·
owner decision 2026-12-20.
Evidence:

- `checkFossDependencies` passes on the foss classpath; pointed at the play classpath it fails, listing
  `com.google.android.datatransport:transport-api`, `com.google.android.gms:play-services-base` and the rest.
- The foss release APK's dex holds no `com.google.firebase`, `com.google.android.gms` or
  `com.google.android.datatransport` class, and its manifest no Google component; the UnifiedPush connector (in
  `:composeApp`, both flavors) brings only Tink.
