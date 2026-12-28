# ProGuard rules for the desktop release build (`buildTypes.release.proguard` in build.gradle.kts).
# The Compose plugin adds its own Compose/Kotlin/coroutines rules and keeps the main class; libraries' reflection
# rules are added here because desktop ProGuard does not read META-INF/proguard consumer rules automatically.

# ProGuard's notes (duplicate META-INF resources, keep-rule descriptor classes, reflective access) are informational
# but run to hundreds of lines per release build, flooding CI logs. Keep warnings and errors; drop all notes.
# The explicit wildcard is needed: the Compose default rules already add note filters, so a bare -dontnote adds none.
-dontnote **

# whyoleg cryptography loads its JDK provider container and the BouncyCastle-backed security provider through
# ServiceLoader (META-INF/services). Without these the provider is not found and setup fails.
-keep class dev.whyoleg.cryptography.providers.jdk.JdkCryptographyProviderContainer { *; }
-keep class dev.whyoleg.cryptography.providers.jdk.bc.BcDefaultJdkSecurityProvider { *; }

# BouncyCastle's JCA provider registers its algorithm classes by name through reflection (Ed25519, X25519,
# ChaCha20-Poly1305, HMAC, SHA-256); without the package kept a release build fails setup with
# "no such algorithm: Ed25519 for provider BC". Keep the whole provider package so later-used algorithms survive too.
-keep class org.bouncycastle.jcajce.provider.** { *; }

# SQLite JDBC is discovered by DriverManager from META-INF/services/java.sql.Driver, and its native methods are
# bound by JNI using the class and method names.
-keep class org.sqlite.** { *; }

# java-keyring picks its platform backend by reflectively constructing KeyringStorageType's class object.
-keep class com.github.javakeyring.** { *; }

# On macOS the keyring (MacKeychainKeyringSessionFactory) calls the jkeychain JNI library (osxkeychain.so, brought in
# by java-keyring), which binds pt.davidafsilva.apple.OSXKeychain's native methods by class and method name. Without
# this rule the JNI binding fails and no key can be read or stored.
-keep class pt.davidafsilva.apple.** { *; }

# dbus-java discovers its unix-socket transport through ServiceLoader and reflects over DBusInterface proxies, their
# annotations and member names (notifications, portals, keyring's secret service).
-keep class org.freedesktop.dbus.** { *; }
-keep interface * implements org.freedesktop.dbus.interfaces.DBusInterface { *; }
# It builds a received signal through its constructor; without this the screen lock and portals are never heard.
-keep class * extends org.freedesktop.dbus.messages.DBusSignal { *; }
# It reads a struct's and a tuple's fields by their @Position and builds them through their constructors; without this
# the tray icon has no picture and no menu.
-keep class * extends org.freedesktop.dbus.Container { *; }

# D-Bus proxies and kotlinx.serialization read runtime annotations; keep them and the generic/exception metadata.
-keepattributes *Annotation*,AnnotationDefault,Signature,InnerClasses,EnclosingMethod,Exceptions

# Enum.valueOf(String) finds an enum's constants by calling its values() through reflection. ProGuard strips a values()
# no code calls, and every valueOf then throws "... is not an enum class": the file stores could not read their rows
# (FileSealKind). Android's default rules already keep both.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# webrtc-java is a JNI library: libwebrtc-java resolves Java classes, fields and methods by name.
-keep class dev.onvoid.webrtc.** { *; }

# JNA maps Library interfaces, Callback interfaces and Structure fields by reflection.
-keep class com.sun.jna.** { *; }
-keep interface * extends com.sun.jna.Library { *; }
-keep interface * extends com.sun.jna.Callback { *; }
-keep class * extends com.sun.jna.Structure { <fields>; }

# The JetBrains Runtime implements the jbr-api interfaces itself and binds their methods by name, so ProGuard sees no
# implementation and strips the methods and their calls. Without this the title bar cannot move the window
# (WindowMove), and on Windows it cannot tell which spots are title bar (WindowDecorations.CustomTitleBar).
-keep class com.jetbrains.** { *; }

# JNativeHook resolves native callbacks by class and method name.
-keep class com.github.kwhat.jnativehook.** { *; }

# composemediaplayer's platform NativeBridge classes are loaded by Class.forName (VideoSupport.jvm.kt) and call JNI.
-keep class io.github.kdroidfilter.composemediaplayer.** { *; }

# kmp-tor's noexec resource loader declares JNI methods (the exec loader is used on desktop, the rule comes from the
# library's own META-INF/proguard/resource_noexec_tor.pro).
-keep class io.matthewnelson.kmp.tor.resource.noexec.tor.internal.KmpTorApi { *; }

# Coil discovers its network fetcher through ServiceLoader.
-keep class coil3.network.ktor3.internal.KtorNetworkFetcherServiceLoaderTarget { *; }

# ProGuard 7.8's optimizer rewrites Okio__OkioKt.buffer(Source) to return RealBufferedSource while leaving the
# bytecode's BufferedSource cast, producing a VerifyError (Bad return type) on the first buffered Coil read. Keep the
# Kotlin multi-file facade class so its methods are not optimized.
-keep class okio.Okio__OkioKt { *; }

# Ktor client engines are discovered through ServiceLoader (ktor-client-okhttp's engine, used by Coil's network
# fetcher), and Ktor's volatile fields are updated with AtomicFU (rules from ktor's META-INF/proguard/ktor.pro).
-keep class io.ktor.client.engine.** implements io.ktor.client.HttpClientEngineContainer { *; }
-keepclassmembers class io.ktor.** {
    volatile <fields>;
}
-keepclassmembernames class io.ktor.** {
    volatile <fields>;
}

# jsvg reads its @ElementType/@Category annotations by reflection, and annotation values reference enum constants
# ProGuard would otherwise strip ("EnumConstantNotPresentException: Category.Container"). Keep the library whole;
# it is small and its logging implementation is looked up through ServiceLoader too.
-keep class com.github.weisj.jsvg.** { *; }
# Its compile-time OSGi/ErrorProne annotations and its MethodHandle signature calls are absent from ProGuard's view.
-dontwarn com.github.weisj.jsvg.**

# OkHttp's optional TLS providers and its GraalVM support are not on the desktop's class path; it looks for each and
# falls back to the JDK's own TLS.
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.graalvm.nativeimage.**
-dontwarn com.oracle.svm.core.annotate.**

# kmp-process reads the PID through java.lang.management on a desktop JVM only.
-dontwarn java.lang.management.**
