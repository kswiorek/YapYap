@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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

// TODO [Finishing Touches]: JVM module access for the JBR Wayland fractional-scaling workaround in
//  composeApp/src/jvmMain/kotlin/org/yapyap/main.kt (JBR-9704/JBR-10596). It lets the startup recheck
//  re-apply the entered output's GraphicsConfiguration. Check whether the JBR version in use still has
//  the bug; if it is fixed, remove this flag block, the hot-run wiring below, and the main.kt workaround.
val waylandScaleSyncJvmArgs = if (System.getProperty("os.name").startsWith("Linux")) {
    listOf(
        "--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt.wl=ALL-UNNAMED",
    )
} else {
    emptyList()
}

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
        }
    }

    jvm()

    sourceSets.all {
        languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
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
            // Images for attachments and link embeds (docs/gui/11-files-and-embeds.md §2).
            implementation(libs.coil.compose)
            implementation(libs.markdown.renderer)
            implementation(libs.coil.network.ktor3)
            implementation(libs.compose.media.player)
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
                // flavor's, in :androidApp alone (docs/mobile/push-notifications.md, Settled Decision 6).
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
            implementation(libs.ktor.client.java)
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
    }
}

// The IntelliJ hot-run configurations use Compose Hot Reload tasks such as `hotRunJvm` instead of `run`,
// so they do not inherit compose.desktop.application.jvmArgs. These flags are part of the Wayland scale
// workaround described above (TODO [Finishing Touches]).
tasks.withType<JavaExec>().configureEach {
    if (name.startsWith("hotRun") || name.startsWith("hotDev")) {
        jvmArgs(*waylandScaleSyncJvmArgs.toTypedArray())
    }
}

compose.desktop {
    application {
        mainClass = "org.yapyap.MainKt"
        jvmArgs(*waylandScaleSyncJvmArgs.toTypedArray())
        // Run and package on the JetBrains Runtime: only it lets the custom title bar hand a drag to
        // the window manager (WindowMove in jbr-api). Found locally or provisioned by foojay.
        javaHome = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(25)
            vendor = JvmVendorSpec.JETBRAINS
        }.get().metadata.installationPath.asFile.absolutePath

        buildTypes {
            // TODO: re-enable ProGuard for release builds with proper -keep rules
            // (whyoleg crypto providers, java-keyring, dbus, sqlite, webrtc,
            // SQLDelight drivers, app entry points). Shrinking currently strips
            // reflectively loaded classes while keeping META-INF/services files,
            // so release builds fail in ways debug builds don't.
            release {
                proguard {
                    isEnabled.set(false)
                }
            }
        }

        nativeDistributions {
            // No Rpm here: packageReleaseLinuxRpm below builds it with our own spec.
            targetFormats(TargetFormat.Msi, TargetFormat.Deb, TargetFormat.AppImage, TargetFormat.Exe)
            packageName = "YapYap"
            packageVersion = providers.gradleProperty("appVersion").get()
            // Ship the full JDK runtime instead of a jdeps-stripped image.
            // Stripped images break libraries that load JDK classes reflectively
            // (dbus-java SASL needs jdk.security.auth, sqlite needs java.sql, ...):
            // works in dev (full JDK) but fails only in the packaged app.
            // Costs some download size; revisit with a curated module list later.
            includeAllModules = true
            // dbus-java SASL auth needs UnixSystem, which lives in jdk.security.auth.
            // jdeps doesn't detect it (loaded reflectively), so without this the
            // packaged runtime throws BackendNotSupportedException for every keyring.
            modules("jdk.security.auth")
            // Brand mark (sources + rasters in composeApp/icons, vectors in CMP
            // drawable res). Formats are per-OS: .icns macOS, .ico Windows, .png Linux.
            macOS {
                iconFile.set(project.file("icons/icon-macos.icns"))
            }
            windows {
                iconFile.set(project.file("icons/icon-windows.ico"))
            }
            linux {
                iconFile.set(project.file("icons/icon-linux.png"))
                // The desktop entry's Categories: without one the menu files it under Lost & Found.
                menuGroup = "Network;InstantMessaging;Chat;"
                appCategory = "net"
            }
        }
    }
}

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
        icon.asFile.copyTo(resources.resolve("$appName.png"))
    }
    executable = File(app.javaHome, "bin/jpackage").path
    args(
        "--type", "rpm",
        "--app-image", appImage.get().asFile.path,
        "--resource-dir", resources.path,
        "--name", appName,
        "--app-version", app.nativeDistributions.packageVersion!!,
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
