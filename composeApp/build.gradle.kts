@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.*

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    kotlin("plugin.serialization") version "2.3.20"
}

val appVersion = "0.2.2"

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

fun hasAndroidSdkConfigured(): Boolean {
    val localPropertiesFile = rootProject.file("local.properties")

    if (localPropertiesFile.exists()) {
        val properties = Properties()
        localPropertiesFile.inputStream().use(properties::load)
        if (!properties.getProperty("sdk.dir").isNullOrBlank()) {
            return true
        }
    }

    return !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank() || !System.getenv("ANDROID_HOME").isNullOrBlank()
}

val enableAndroid = providers.gradleProperty("enableAndroid")
    .map(String::toBoolean)
    .orElse(hasAndroidSdkConfigured())
    .get()

if (enableAndroid) {
    apply(plugin = "com.android.application")
}

kotlin {
    if (enableAndroid) {
        androidTarget {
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
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.ktor.client.mock)
        }
        if (enableAndroid) {
            androidMain.dependencies {
                implementation(libs.compose.uiToolingPreview)
                implementation(libs.androidx.activity.compose)
                implementation(libs.ktor.client.okhttp)
                // Animated GIF/WebP through Coil on Android; the other targets animate through Skia.
                implementation(libs.coil.gif)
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

if (enableAndroid) {
    extensions.configure<com.android.build.api.dsl.ApplicationExtension>("android") {
        namespace = "org.yapyap"
        compileSdk = libs.versions.android.compileSdk.get().toInt()

        // IntelliJ's Android plugin treats a file at src/androidMain/AndroidManifest.xml as proof
        // that the project is Android and then refuses to sync without an SDK. Keeping the manifest
        // in a non-conventional folder lets the project sync SDK-free when Android is disabled.
        sourceSets.getByName("main").manifest.srcFile("src/androidMain/manifest/AndroidManifest.xml")

        defaultConfig {
            applicationId = "org.yapyap"
            minSdk = libs.versions.android.minSdk.get().toInt()
            targetSdk = libs.versions.android.targetSdk.get().toInt()
            versionCode = 1
            versionName = appVersion
        }
        packaging {
            resources {
                excludes += "/META-INF/{AL2.0,LGPL2.1}"
            }
        }
        buildTypes {
            getByName("release") {
                isMinifyEnabled = false
            }
        }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_11
            targetCompatibility = JavaVersion.VERSION_11
        }
    }

    dependencies {
        add("debugImplementation", libs.compose.uiTooling)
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
            targetFormats(
                TargetFormat.Msi, TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.AppImage,
                TargetFormat.Exe
            )
            packageName = "YapYap"
            packageVersion = appVersion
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

// Newlines inside <string>/<item> values render as blank lines in the app (CMP
// does not collapse them like Android res does), so values must stay single
// line. Fails the build with the offending keys instead of shipping weird gaps.
val checkComposeStringValues by tasks.registering {
    // Trivial file check; not worth making configuration-cache compatible.
    notCompatibleWithConfigurationCache("Reads the string files directly on execution")
    doLast {
        val pattern = Regex("""<(string|item)\b[^>]*name="([^"]+)"[^>]*>(.*?)</\1>""", RegexOption.DOT_MATCHES_ALL)
        val bad = file("src/commonMain/composeResources/values").listFiles { it: File -> it.extension == "xml" }
            .orEmpty()
            .flatMap { values -> pattern.findAll(values.readText()).toList() }
            .filter { it.groupValues[3].contains('\n') || it.groupValues[3] != it.groupValues[3].trim() }
            .map { it.groupValues[2] }
        if (bad.isNotEmpty()) {
            throw GradleException(
                "String resource values must be single-line (newlines render as blank lines): " +
                        bad.joinToString(", "),
            )
        }
    }
}

tasks.named("check") {
    dependsOn(checkComposeStringValues)
}
