# R8 rules for the release build, beyond those the libraries ship themselves (org.webrtc, SQLCipher, kmp-tor,
# WorkManager, ktor, kotlinx-serialization, coroutines, Coil, Media3, and in the play flavor Firebase, whose rules keep
# the component registrars it finds through manifest meta-data). SQLDelight generates plain code and needs none. The
# UnifiedPush connector ships no rules and needs none: the system reaches its components and our push services
# through the manifest, which AAPT keeps, and it calls Tink's WebPush primitives directly (no keysets, no protobuf).

# The crypto provider (cryptography-kotlin's JDK provider over BouncyCastle) asks BouncyCastle's JCA provider for
# Ed25519, X25519, ChaCha20-Poly1305, HMAC and SHA-256 by name, and that provider loads its algorithm classes by
# name, which R8 cannot see: without this a release build has no Ed25519 ("no such algorithm: Ed25519 for provider
# BC") and setup fails. The whole provider package, so that an algorithm used later is there too.
-keep class org.bouncycastle.jcajce.provider.** { *; }

# kmp-process (kmp-tor's process launcher) reads the PID through java.lang.management on a desktop JVM only.
-dontwarn java.lang.management.**
