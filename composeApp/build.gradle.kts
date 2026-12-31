@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    kotlin("plugin.serialization") version "2.3.20"
}

// Set by settings.gradle.kts: the Android target needs the SDK.
val enableAndroid = gradle.extra["enableAndroid"] as Boolean

val isLinuxHost = System.getProperty("os.name").orEmpty().lowercase().contains("linux")
val isWindowsHost = System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")
val isMacOsHost = System.getProperty("os.name").orEmpty().lowercase().let { "mac" in it || "darwin" in it }

// TODO [Finishing Touches]: JVM module access for the JBR Wayland fractional-scaling workaround in
//  composeApp/src/jvmMain/kotlin/org/yapyap/main.kt (JBR-9704/JBR-10596). It lets the startup recheck
//  re-apply the entered output's GraphicsConfiguration. Check whether the JBR version in use still has
//  the bug; if it is fixed, remove this flag block, the hot-run wiring below, and the main.kt workaround.
val waylandScaleSyncJvmArgs = if (isLinuxHost) {
    listOf(
        "--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt.wl=ALL-UNNAMED",
    )
} else {
    emptyList()
}

// A stream's window goes fullscreen the Mac's own way through com.apple.eawt (WindowFullScreen.kt).
val macFullScreenJvmArgs = if (isMacOsHost) {
    listOf("--add-exports=java.desktop/com.apple.eawt=ALL-UNNAMED")
} else {
    emptyList()
}

// The JVM's own limit is a quarter of the machine's memory, and what waits for the garbage collector grows with it: on
// 64 GB, small handles to large native buffers could hold more than the machine has.
val desktopHeapJvmArgs = listOf("-Xmx2g")

if (enableAndroid) {
    apply(plugin = "com.android.kotlin.multiplatform.library")
}

kotlin {
    if (enableAndroid) {
        // The GUI and its Android actuals; the app around them is :androidApp.
        extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "org.yapyap.composeapp"
            compileSdk = libs.versions.android.compileSdk.get().toInt()
            minSdk = libs.versions.android.minSdk.get().toInt()
            withHostTest {}
            // Packs the Compose resources into the library for the app to merge.
            androidResources {
                enable = true
            }
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
            }
        }
    }

    listOf(
        iosArm64(),
        iosSimulatorArm64(),
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
            if (buildType == NativeBuildType.RELEASE) {
                // The whole-program analyses need more than 6 GB of memory for this GUI. Without them the app is larger
                // and somewhat slower.
                freeCompilerArgs += "-Xdisable-phases=DevirtualizationAnalysis,DCEPhase," +
                        "RemoveRedundantCallsToStaticInitializersPhase,EscapeAnalysis"
            }
        }
    }

    jvm()

    // skiaMain (below) is wired by hand, which turns the default hierarchy off unless it is applied explicitly.
    applyDefaultHierarchyTemplate()

    sourceSets.all {
        languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
        // Virtual time: runCurrent, advanceTimeBy, UnconfinedTestDispatcher.
        if (name.endsWith("Test")) languageSettings.optIn("kotlinx.coroutines.ExperimentalCoroutinesApi")
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            // The runtime API surfaces StateFlows; the GUI collects them with its own copy.
            implementation(libs.kotlinx.coroutinesCore)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.navigationevent.compose)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
            // FontAwesome as Compose ImageVectors (crisp vectors, tintable, no
            // font files or measurement hacks). KMP: same icons on every platform.
            implementation(libs.composeIcons.fontAwesome)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            // Images for attachments and link embeds (docs/modules/gui/11-files-and-embeds.md §2).
            implementation(libs.coil.compose)
            implementation(libs.markdown.renderer)
            implementation(libs.coil.network.ktor3)
            implementation(libs.compose.media.player.get().toString()) {
                // Published among its runtime dependencies by mistake. It registers a main dispatcher and an exception
                // handler by name; ProGuard strips both classes, and Dispatchers.Main then fails in the desktop's release
                // build, so no video plays.
                exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-test")
            }
            implementation(libs.ktor.client.core)
            implementation(libs.qrcode.kotlin)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.ktor.client.mock)
        }
        jvmTest.dependencies {
            implementation(libs.zxing.core)
        }
        if (enableAndroid) {
            androidMain.dependencies {
                implementation(libs.ktor.client.okhttp)
                // Notifications and the node service across Android versions (NotificationCompat, channels), and the
                // FileProvider a received file opens through.
                implementation(libs.androidx.core.ktx)
                // The document pickers' result launchers, which MainActivity registers.
                implementation(libs.androidx.activity)
                // The periodic background mode's sync runs (no Google Play Services: JobScheduler underneath).
                implementation(libs.androidx.work.runtime)
                // Animated GIF/WebP through Coil on Android; the other targets animate through Skia.
                implementation(libs.coil.gif)
                // Invite QR scanning: CameraX preview/analysis and ZXing core decoding (Apache-2.0, no Play Services).
                implementation(libs.androidx.camera.core)
                implementation(libs.androidx.camera.camera2)
                implementation(libs.androidx.camera.lifecycle)
                implementation(libs.androidx.camera.view)
                implementation(libs.zxing.core)
                // UnifiedPush wakes in both of :androidApp's flavors (FOSS, no Play services); FCM is the play
                // flavor's, in :androidApp alone (docs/modules/mobile/push-notifications.md, Settled Decision 6).
                implementation(libs.unifiedpush.connector)
            }
            getByName("androidHostTest").dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutinesTest)
                implementation(libs.zxing.core)
            }
        }
        jvmMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutinesSwing)
            // SVG renderer for runtime theme icons (window caption glyphs load
            // from the OS icon theme as SVG files — Compose can't decode those).
            // Bundled icons stay as CMP drawable resources (no dep needed there).
            implementation(libs.jsvg)
            // JetBrains Runtime API: hands a title-bar drag to the window manager (snapping, edge
            // gestures, moving partly off screen). Every call is guarded, so another JDK falls back.
            implementation(libs.jbr.api)
            // The engine the core has already, and the only one: Ktor picks any it finds.
            implementation(libs.ktor.client.okhttp)
            // Calls into GStreamer before the video player loads it (VideoSupport.jvm.kt).
            implementation(libs.jna)
            // Linux desktop integration: notifications and the XDG portal file dialogs.
            implementation(libs.dbus.java.core)
            implementation(libs.dbus.java.transport.native.unixsocket)
            // The push-to-talk key while another window has focus, where no portal offers global shortcuts.
            implementation(libs.jnativehook)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        // What runs on both JVMs, the desktop's and Android's (java.net, java.security).
        val jvmCommonMain = create("jvmCommonMain") {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmCommonMain)
        if (enableAndroid) androidMain.get().dependsOn(jvmCommonMain)
        // The targets Compose draws with Skia on, which is all but Android.
        val skiaMain = create("skiaMain") {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(skiaMain)
        iosMain.get().dependsOn(skiaMain)
    }
}

// Post-process ProGuard's output jars:
// 1. ProGuard rewrites classes inside signed dependency jars (BouncyCastle, hkdf) while copying their META-INF/*.SF
//    and *.RSA/*.DSA back out, so the JVM rejects the rewritten classes with a SHA digest error. Drop the signature
//    files; nothing here checks those dependency jars' original signatures.
// 2. The jar-distributed native loaders (kmp-tor, sqlite-jdbc, JNA, JNativeHook, composemediaplayer, jkeychain) ship
//    every OS/arch or OS variant in one jar. Keep only the ones the current target can load; the others are tens of
//    megabytes in the desktop app image and RPM.
tasks.withType<AbstractProguardTask>().configureEach {
    doLast {
        val signatureFile = Regex("""META-INF/[^/]+\.(SF|RSA|DSA|EC)""")
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val normalizedArch = when {
            "aarch64" in arch || "arm64" in arch -> "aarch64"
            "x86_64" in arch || "amd64" in arch -> "x86_64"
            arch.startsWith("arm") -> "arm"
            arch == "x86" || arch == "i386" || arch == "i686" -> "x86"
            else -> arch
        }
        val linuxMusl = os.contains("linux") && (
                File("/etc/alpine-release").isFile ||
                        File("/etc/os-release").takeIf { it.isFile }?.readText().orEmpty().contains("ID=alpine")
                )
        val isLinux = os.contains("linux")
        val isMac = os.contains("mac") || os.contains("darwin")
        val isWindows = os.contains("win")
        val isFreeBsd = os.contains("freebsd")

        val torHost = when {
            isLinux && linuxMusl -> "linux-musl"
            isLinux -> "linux-libc"
            isMac -> "macos"
            isWindows -> "mingw"
            isFreeBsd -> "freebsd"
            else -> null
        }
        val torArch = when (normalizedArch) {
            "aarch64" -> "aarch64"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            "arm" -> "armv7"
            else -> normalizedArch
        }
        val sqliteOs = when {
            isLinux && linuxMusl -> "Linux-Musl"
            isLinux -> "Linux"
            isMac -> "Mac"
            isWindows -> "Windows"
            isFreeBsd -> "FreeBSD"
            else -> null
        }
        val sqliteArch = when (normalizedArch) {
            "x86_64" -> "x86_64"
            "aarch64" -> "aarch64"
            "x86" -> "x86"
            else -> null // arm variants differ in SQLite's names; leave them all
        }
        val jnaPlatform = when {
            isLinux && normalizedArch == "x86_64" -> "linux-x86-64"
            isLinux && normalizedArch == "aarch64" -> "linux-aarch64"
            isLinux && normalizedArch == "x86" -> "linux-x86"
            isLinux && normalizedArch == "arm" -> "linux-arm"
            isMac && normalizedArch == "aarch64" -> "darwin-aarch64"
            isMac && normalizedArch == "x86_64" -> "darwin-x86-64"
            isWindows && normalizedArch == "x86_64" -> "win32-x86-64"
            isWindows && normalizedArch == "aarch64" -> "win32-aarch64"
            isWindows && normalizedArch == "x86" -> "win32-x86"
            else -> null
        }
        val jnativeOs = when {
            isLinux -> "linux"
            isMac -> "darwin"
            isWindows -> "windows"
            else -> null
        }
        val jnativeArch = when (normalizedArch) {
            "aarch64" -> "arm64"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            "arm" -> "arm"
            else -> null
        }
        val mediaPlatform = when {
            isLinux && normalizedArch == "x86_64" -> "linux-x86-64"
            isLinux && normalizedArch == "aarch64" -> "linux-aarch64"
            isMac && normalizedArch == "x86_64" -> "darwin-x86-64"
            isMac && normalizedArch == "aarch64" -> "darwin-aarch64"
            isWindows && normalizedArch == "x86_64" -> "win32-x86-64"
            isWindows && normalizedArch == "aarch64" -> "win32-arm64"
            else -> null
        }

        fun dropNativeResource(name: String): Boolean {
            if (name.endsWith("/")) return false
            val torNativePrefix = listOf(
                "io/matthewnelson/kmp/tor/resource/lib/tor/native/",
                "io/matthewnelson/kmp/tor/resource/exec/tor/native/",
                "io/matthewnelson/kmp/tor/resource/noexec/tor/native/",
            ).firstOrNull { name.startsWith(it) }
            if (torNativePrefix != null) {
                val parts = name.removePrefix(torNativePrefix).split('/')
                return when {
                    torHost == null -> false
                    parts.size >= 3 -> !(parts[0] == torHost && parts[1] == torArch)
                    parts.size == 2 -> parts[0] != torHost
                    else -> false
                }
            }
            if (name.startsWith("org/sqlite/native/")) {
                val parts = name.removePrefix("org/sqlite/native/").split('/')
                return sqliteOs != null && parts.size >= 3 &&
                        !(parts[0] == sqliteOs && (sqliteArch == null || parts[1] == sqliteArch))
            }
            if (name.startsWith("com/sun/jna/")) {
                val parts = name.removePrefix("com/sun/jna/").split('/')
                return jnaPlatform != null && parts.size >= 2 &&
                        "jnidispatch." in parts[1] && parts[0] != jnaPlatform
            }
            if (name.startsWith("com/github/kwhat/jnativehook/lib/")) {
                val parts = name.removePrefix("com/github/kwhat/jnativehook/lib/").split('/')
                return jnativeOs != null && jnativeArch != null && parts.size >= 3 &&
                        !(parts[0] == jnativeOs && parts[1] == jnativeArch)
            }
            if (name.startsWith("composemediaplayer/native/")) {
                val parts = name.removePrefix("composemediaplayer/native/").split('/')
                return mediaPlatform != null && parts.size >= 2 && parts[0] != mediaPlatform
            }
            if (name == "osxkeychain.so") return !isMac
            return false
        }

        destinationDir.get().asFile.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "jar" }
            .forEach { jar ->
                val dropped = ZipFile(jar).use { zip ->
                    zip.entries().asSequence().map { it.name }
                        .filter { signatureFile.matches(it) || dropNativeResource(it) }
                        .toList()
                }
                if (dropped.isEmpty()) return@forEach
                val tmp = jar.resolveSibling("${jar.name}.tmp")
                ZipFile(jar).use { zip ->
                    ZipOutputStream(tmp.outputStream().buffered()).use { out ->
                        val droppedSet = dropped.toHashSet()
                        zip.entries().asSequence().filter { it.name !in droppedSet }.forEach { entry ->
                            out.putNextEntry(ZipEntry(entry.name))
                            zip.getInputStream(entry).use { it.copyTo(out) }
                            out.closeEntry()
                        }
                    }
                }
                Files.move(tmp.toPath(), jar.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
    }
}

// The IntelliJ hot-run configurations use Compose Hot Reload tasks such as `hotRunJvm` instead of `run`,
// so they do not inherit compose.desktop.application.jvmArgs. These flags are part of the Wayland scale
// workaround described above (TODO [Finishing Touches]).
tasks.withType<JavaExec>().configureEach {
    if (name.startsWith("hotRun") || name.startsWith("hotDev")) {
        jvmArgs(*desktopHeapJvmArgs.toTypedArray())
        jvmArgs(*waylandScaleSyncJvmArgs.toTypedArray())
        jvmArgs(*macFullScreenJvmArgs.toTypedArray())
    }
}

val appVersion = providers.gradleProperty("appVersion").get()
val appReleaseNumbers = gradle.extra["appReleaseNumbers"] as String

// Windows Installer upgrades only to a higher version and compares three plain numbers, so the last one also ranks a
// beta below its release: 1.2.3 is 1.2.399 and its beta 4 is 1.2.304. A nightly counts days instead (1.2.10362), above
// every release's number. Its rank does not matter, since jpackage's installer also replaces a higher version, but two
// nightlies of one tag must differ: Windows refuses another package of the installed version.
fun windowsPackageVersion(): String {
    val (major, minor, patch) = appReleaseNumbers.split('.').map(String::toInt)
    val nightly = gradle.extra["appNightlyDate"] as String
    val number = if (nightly.isEmpty()) {
        patch * 100 + gradle.extra["appBuildNumber"] as Int
    } else {
        val day = LocalDate.parse(nightly, DateTimeFormatter.BASIC_ISO_DATE)
        10_000 + ChronoUnit.DAYS.between(LocalDate.of(2026, 1, 1), day).toInt()
    }
    return "$major.$minor.$number"
}

val isArm64Host = System.getProperty("os.arch").orEmpty().lowercase().let { "aarch64" in it || "arm64" in it }

// jpackage on macOS requires a CFBundleVersion whose MAJOR is greater than zero; pre-1.0 versions map 0.x.y to 1.x.y.
fun macosPackageVersion(version: String): String {
    val parts = version.split(".")
    return if (parts.firstOrNull() == "0") (listOf("1") + parts.drop(1)).joinToString(".") else version
}

compose.desktop {
    application {
        mainClass = "org.yapyap.MainKt"
        jvmArgs(*desktopHeapJvmArgs.toTypedArray())
        jvmArgs(*waylandScaleSyncJvmArgs.toTypedArray())
        jvmArgs(*macFullScreenJvmArgs.toTypedArray())
        // The version as the app compares it (DesktopUpdater): a package's own can be written differently.
        jvmArgs("-Dyapyap.version=$appVersion")
        // Run and package on the JetBrains Runtime: only it lets the custom title bar hand a drag to
        // the window manager (WindowMove in jbr-api). Found locally or provisioned by foojay.
        javaHome = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(25)
            vendor = JvmVendorSpec.JETBRAINS
        }.get().metadata.installationPath.asFile.absolutePath

        buildTypes {
            release {
                proguard {
                    // ProGuard 7.8 supports the JetBrains Runtime 25 jmods (the default 7.7 does not).
                    version.set(libs.versions.proguard.get())
                    configurationFiles.from(file("proguard-rules.pro"))
                }
            }
        }

        nativeDistributions {
            // No Rpm here: packageReleaseLinuxRpm below builds it with our own spec. On macOS and Windows AppImage must stay
            // out of targetFormats: packageReleaseAppImage would then be part of packageReleaseDistributionForCurrentOS
            // and rebuild the app image over createReleaseDistributable's output without its release runtime.
            if (isMacOsHost) {
                targetFormats(TargetFormat.Dmg)
            } else if (isWindowsHost) {
                targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            } else {
                targetFormats(TargetFormat.Deb, TargetFormat.AppImage)
            }
            packageName = "YapYap"
            packageVersion = appReleaseNumbers
            // The publisher Windows shows for the installed app; "Unknown" without it.
            vendor = "YapYap"
            // Curated jlink runtime instead of every JBR module: includeAllModules pulled in JCEF's Chromium
            // (~250 MB libcef plus ~50 MB locales) and the full JDK toolchain. The list keeps what jdeps found
            // plus the JDK modules loaded reflectively (jdeps misses those): java.sql for SQLite JDBC,
            // jdk.net for dbus-java's unix-socket transport, and
            // jdk.security.auth for dbus-java SASL's UnixSystem (without it every keyring throws
            // BackendNotSupportedException). java.desktop brings java.xml/java.prefs/java.datatransfer.
            includeAllModules = false
            modules(
                "java.instrument",
                "java.management",
                "java.security.sasl",
                "java.sql",
                "jdk.net",
                "jdk.security.auth",
                "jdk.unsupported",
            )
            // Brand mark (sources + rasters in composeApp/icons, vectors in CMP
            // drawable res). Formats are per-OS: .icns macOS, .ico Windows, .png Linux.
            macOS {
                iconFile.set(project.file("icons/icon-macos.icns"))
                packageVersion = macosPackageVersion(appReleaseNumbers)
                bundleID = "org.yapyap.YapYap"
                appCategory = "public.app-category.social-networking"
                // JVM and device entitlements for the app signature (Compose's ad-hoc signer on Apple Silicon, the
                // Intel ad-hoc task below, and a later Developer ID signature/notarization). The bundled runtime's
                // files get only the JVM entitlements, as in Compose's own default.
                entitlementsFile.set(project.file("packaging/macos/entitlements.plist"))
                runtimeEntitlementsFile.set(project.file("packaging/macos/runtime-entitlements.plist"))
                // TCC usage strings for devices WebRTC opens; macOS terminates the process on camera/microphone
                // access without them. The local network prompt covers WebRTC peers on the same network.
                // App Nap slows down an app with no visible window: messages must keep coming while it is minimized.
                infoPlist {
                    extraKeysRawXml = """
                        <key>LSAppNapIsDisabled</key>
                        <true/>
                        <key>NSMicrophoneUsageDescription</key>
                        <string>YapYap uses the microphone for voice calls and voice messages.</string>
                        <key>NSCameraUsageDescription</key>
                        <string>YapYap uses the camera for video calls.</string>
                        <key>NSScreenCaptureUsageDescription</key>
                        <string>YapYap uses screen recording to share your screen or a window in calls.</string>
                        <key>NSAudioCaptureUsageDescription</key>
                        <string>YapYap records other apps' sound to send it with a screen you share.</string>
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>YapYap connects to peers on your local network for WebRTC calls and file transfers.</string>
                    """.trimIndent()
                }
            }
            windows {
                iconFile.set(project.file("icons/icon-windows.ico"))
                packageVersion = windowsPackageVersion()
                // Never change it: the installer finds the version it replaces by it (docs/modules/updates.md §4.3).
                upgradeUuid = "2d63b8bb-01f6-4ab0-a8fa-945a67f0c59e"
            }
            linux {
                iconFile.set(project.file("icons/icon-linux.png"))
                // rpm ranks 1.2.3~beta4 below 1.2.3, and 1.2.3~beta4+20270131 between beta 4 and beta 5.
                packageVersion = appVersion.replace("-nightly", "+").replace('-', '~')
                // The desktop entry's Categories: without one the menu files it under Lost & Found.
                menuGroup = "Network;InstantMessaging;Chat;"
                appCategory = "net"
            }
        }
    }
}

// jpackage's Linux launcher hands itself its start data, mostly the class path, through a pipe and reads it only once.
// A user with very many pipes open gets small ones (8 KB, fs.pipe-user-pages-soft): the data then arrives cut off and the
// launcher crashes before Java starts. So the class path is one jar that names all the others, in their order.
if (isLinuxHost) {
    tasks.matching { it.name == "createReleaseDistributable" }.configureEach {
        val appName = compose.desktop.application.nativeDistributions.packageName!!
        val appDir = layout.buildDirectory.dir("compose/binaries/main-release/app/$appName/lib/app")
        doLast {
            val config = appDir.get().asFile.resolve("$appName.cfg")
            val entry = "app.classpath=\$APPDIR/"
            val (jars, settings) = config.readLines().partition { it.startsWith(entry) }
            check(jars.isNotEmpty() && settings.none { it.startsWith("app.classpath") }) { "Unexpected class path in $config" }
            val manifest = Manifest()
            manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            manifest.mainAttributes[Attributes.Name.CLASS_PATH] = jars.joinToString(" ") { it.removePrefix(entry) }
            JarOutputStream(config.resolveSibling("classpath.jar").outputStream(), manifest).close()
            val application = settings.indexOf("[Application]")
            check(application >= 0) { "No [Application] section in $config" }
            config.writeText(
                (settings.take(application + 1) + "${entry}classpath.jar" + settings.drop(application + 1))
                    .joinToString("\n", postfix = "\n"),
            )
        }
    }
}

// The Windows launcher is changed in the app image (packaging/windows/utf8-launcher.ps1 says why), and the installers are
// built from that image rather than from one of their own.
if (isWindowsHost) {
    tasks.matching { it.name == "createReleaseDistributable" }.configureEach {
        val appName = compose.desktop.application.nativeDistributions.packageName!!
        val launcher = layout.buildDirectory.file("compose/binaries/main-release/app/$appName/$appName.exe")
        val script = layout.projectDirectory.file("packaging/windows/utf8-launcher.ps1")
        inputs.file(script)
        doLast {
            val process = ProcessBuilder(
                "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-File", script.asFile.path, "-Launcher", launcher.get().asFile.path,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "Could not change the launcher: $output" }
        }
    }
    // The plugin hands jpackage an empty resource directory and has no setting for another one, so the installers are
    // packaged here, by jpackage, with our template: jpackage's own deletes the user's files
    // (packaging/windows/installer/main.wxs says how). The plugin's tasks only stand for these.
    listOf("msi", "exe").forEach { type ->
        val capitalized = type.replaceFirstChar(Char::uppercase)
        val packaging = tasks.register<Exec>("packageReleaseWindows$capitalized") {
            group = "compose desktop"
            description = "Packages the release distributable as an $type that removes only its own files."
            // unzipWix: the plugin's download of the WiX tools, which jpackage needs.
            dependsOn("createReleaseDistributable", ":unzipWix")
            val app = compose.desktop.application
            val distributions = app.nativeDistributions
            val windows = distributions.windows
            val appImage = layout.buildDirectory.dir("compose/binaries/main-release/app/${distributions.packageName}")
            val template = layout.projectDirectory.dir("packaging/windows/installer")
            val checkScript = layout.projectDirectory.file("packaging/windows/installer-check.ps1")
            val wix = rootProject.layout.buildDirectory.dir("wix311").get().asFile
            val dest = layout.buildDirectory.dir("compose/binaries/main-release/$type").get().asFile
            inputs.dir(appImage)
            inputs.dir(template)
            inputs.file(checkScript)
            outputs.dir(dest)
            environment("PATH", "$wix${File.pathSeparator}${System.getenv("PATH")}")
            // jpackage refuses to overwrite a package it built before, and marks an exe read-only.
            doFirst {
                dest.listFiles()?.forEach {
                    it.setWritable(true)
                    check(it.delete()) { "Could not delete $it" }
                }
            }
            executable = File(app.javaHome, "bin/jpackage.exe").path
            args(
                "--type", type,
                "--app-image", appImage.get().asFile.path,
                "--resource-dir", template.asFile.path,
                "--name", distributions.packageName!!,
                "--app-version", windows.packageVersion!!,
                "--vendor", distributions.vendor!!,
                "--win-upgrade-uuid", windows.upgradeUuid!!,
                // Into %LOCALAPPDATA%/YapYap without an administrator, so the app can update itself.
                "--win-per-user-install",
                "--win-dir-chooser",
                // The installer ends without starting the app, so the icon on the desktop is what shows it is installed.
                "--win-shortcut",
                "--win-menu",
                "--win-menu-group", "YapYap",
                "--dest", dest.path,
            )
            // An exe hides the MSI in it, which is built the same way.
            if (type == "msi") doLast {
                val process = ProcessBuilder(
                    "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
                    "-File", checkScript.asFile.path, "-Installer", dest.listFiles().orEmpty().single().path,
                ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { "The installer may delete files that are not its own: $output" }
            }
        }
        tasks.matching { it.name == "packageRelease$capitalized" }.configureEach {
            dependsOn(packaging)
            // Not `enabled`, which the plugin sets itself: the task would then replace our installer with its own.
            onlyIf("the installer is packaged by packageReleaseWindows$capitalized") { false }
        }
    }
}

// Compose's NoCertificateSigner only ad-hoc signs Apple Silicon (arm64) builds; on Intel it removes signatures.
// An unsigned bundle downloaded from a release can be rejected as damaged, so sign the release app image
// ad-hoc on Intel too, after `createReleaseDistributable` and before the dmg is built from it. The script mirrors
// Compose's Apple Silicon order: every runtime executable/dylib, then the runtime bundle, then the app bundle.
val macDeveloperIdSigning = compose.desktop.application.nativeDistributions.macOS.signing.sign.orNull == true
val adhocSignMacApp = tasks.register<Exec>("adhocSignMacApp") {
    group = "compose desktop"
    description = "Ad-hoc signs the Intel macOS release app image when no Developer ID signing is configured."
    val appImage = layout.buildDirectory.dir("compose/binaries/main-release/app/YapYap.app")
    val script = layout.projectDirectory.file("packaging/macos/adhoc-sign.sh")
    val entitlements = layout.projectDirectory.file("packaging/macos/entitlements.plist")
    val runtimeEntitlements = layout.projectDirectory.file("packaging/macos/runtime-entitlements.plist")
    dependsOn("createReleaseDistributable")
    enabled = isMacOsHost && !isArm64Host && !macDeveloperIdSigning
    commandLine(
        "bash",
        script.asFile.absolutePath,
        appImage.get().asFile.absolutePath,
        entitlements.asFile.absolutePath,
        runtimeEntitlements.asFile.absolutePath,
    )
}
tasks.matching { it.name == "packageReleaseDmg" }.configureEach { dependsOn(adhocSignMacApp) }

// The RPM ships its menu entry in /usr/share/applications from a spec of our own
// (packaging/linux/yapyap.spec says why). The plugin clears its jpackage resource
// directory right before it runs jpackage and has no setting for another one, so
// the RPM is packaged here, by jpackage, from the release distributable.
tasks.register<Exec>("packageReleaseLinuxRpm") {
    group = "compose desktop"
    description = "Packages the release distributable as an RPM with its menu entry in the payload."
    dependsOn("createReleaseDistributable")
    val app = compose.desktop.application
    val appImage = layout.buildDirectory.dir("compose/binaries/main-release/app/${app.nativeDistributions.packageName}")
    val packagingDir = layout.projectDirectory.dir("packaging/linux")
    val icon = layout.projectDirectory.file("icons/icon-linux.png")
    val dest = layout.buildDirectory.dir("compose/binaries/main-release/rpm").get().asFile
    // From an app image jpackage ignores --icon and installs Java's own icon as the menu entry's, unless the
    // resource directory holds <app name>.png: so the directory jpackage reads is our spec plus the icon by that name.
    val resources = layout.buildDirectory.dir("jpackage-rpm-resources").get().asFile
    val appName = app.nativeDistributions.packageName!!
    inputs.dir(appImage)
    inputs.dir(packagingDir)
    inputs.file(icon)
    outputs.dir(dest)
    doFirst {
        // jpackage refuses to overwrite a package it built before.
        dest.listFiles()?.forEach { it.delete() }
        resources.deleteRecursively()
        packagingDir.asFile.copyRecursively(resources)
        // rpmbuild sees only the app image, so the spec takes the files beside it by their path.
        resources.resolve("yapyap.spec").apply { writeText(readText().replace("PACKAGING_DIRECTORY", packagingDir.asFile.path)) }
        icon.asFile.copyTo(resources.resolve("$appName.png"))
    }
    executable = File(app.javaHome, "bin/jpackage").path
    args(
        "--type", "rpm",
        "--app-image", appImage.get().asFile.path,
        "--resource-dir", resources.path,
        "--name", appName,
        "--app-version", app.nativeDistributions.linux.packageVersion!!,
        "--linux-menu-group", app.nativeDistributions.linux.menuGroup!!,
        "--linux-app-category", app.nativeDistributions.linux.appCategory!!,
        // From an app image jpackage writes the menu entry only when asked.
        "--linux-shortcut",
        "--dest", dest.path,
    )
}

// Newlines inside <string>/<item> values render as blank lines in the app (CMP
// does not collapse them like Android res does), so values must stay single
// line. Fails the build with the offending keys instead of shipping weird gaps.
val checkComposeStringValues = tasks.register("checkComposeStringValues") {
    // Trivial file check; not worth making configuration-cache compatible.
    notCompatibleWithConfigurationCache("Reads the string files directly on execution")
    doLast {
        val stringPattern = Regex("""<string\b[^>]*name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        val namedItemPattern = Regex("""<item\b[^>]*name="([^"]+)"[^>]*>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
        val pluralsPattern = Regex("""<plurals\b[^>]*name="([^"]+)"[^>]*>(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL)
        val quantityItemPattern = Regex("""<item\b[^>]*quantity="([^"]+)"[^>]*>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)
        val values = file("src/commonMain/composeResources/values").listFiles { it: File -> it.extension == "xml" }
            .orEmpty()
            .flatMap { file ->
                val text = file.readText()
                stringPattern.findAll(text).map { it.groupValues[1] to it.groupValues[2] } +
                    namedItemPattern.findAll(text).map { it.groupValues[1] to it.groupValues[2] } +
                    pluralsPattern.findAll(text).flatMap { plural ->
                        quantityItemPattern.findAll(plural.groupValues[2]).map {
                            "${plural.groupValues[1]}[${it.groupValues[1]}]" to it.groupValues[2]
                        }
                    }
            }
            .toList()
        fun reject(condition: (String) -> Boolean, message: String) {
            val keys = values.filter { condition(it.second) }.map { it.first }
            if (keys.isNotEmpty()) throw GradleException("$message: " + keys.joinToString(", "))
        }
        reject(
            { it.contains('\n') || it != it.trim() },
            "String resource values must be single-line (newlines render as blank lines)",
        )
        reject(
            { "%%" in it },
            "String resource values write a percent sign as a single % (Compose shows %% as is)",
        )
        reject(
            { "\\'" in it },
            "String resource values write an apostrophe as a plain ' (Compose shows \\' as is)",
        )
        reject(
            { "\\\"" in it },
            "String resource values write a double quote as a plain \" (Compose shows \\\" as is)",
        )
    }
}

tasks.named("check") {
    dependsOn(checkComposeStringValues)
}

// GuiApiBoundaryTest reads the GUI's sources itself, including some the JVM tests never compile (androidMain and
// :androidApp), so a change to them must rerun it.
tasks.named<Test>("jvmTest") {
    inputs.dir("src").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("../androidApp/src").withPathSensitivity(PathSensitivity.RELATIVE)
}
