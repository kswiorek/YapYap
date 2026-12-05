@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.*

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary) apply false
    id("app.cash.sqldelight") version "2.3.2"
    kotlin("plugin.serialization") version "2.3.20"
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

// sqlite-driver transitively pulls org.xerial:sqlite-jdbc, but we ship the
// io.github.willena fork instead (libs.sqlite.jdbc). Two jars with the same
// org.sqlite classes on the classpath makes DriverManager pick one depending
// on classpath order, so keep exactly one.
configurations.configureEach {
    exclude(group = "org.xerial", module = "sqlite-jdbc")
}

if (enableAndroid) {
    apply(plugin = "com.android.library")
}

val webrtcNativeClassifier: String? = run {
    val osName = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    when {
        osName.contains("win") -> if (arch.contains("64")) "windows-x86_64" else null
        osName.contains("mac") || osName.contains("darwin") ->
            if (arch.contains("aarch64") || arch.contains("arm64")) "macos-aarch64" else "macos-x86_64"

        osName.contains("linux") ->
            if (arch.contains("aarch64") || arch.contains("arm64")) "linux-aarch64" else "linux-x86_64"

        else -> null
    }
}

kotlin {
    // Strict explicit API mode: SQLDelight 2.x generates explicit modifiers, so generated
    // sources comply. The GUI boundary itself is enforced by PublicApiSurfaceTest (fails CI).
    explicitApi()
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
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
        iosTarget.binaries.all {
            linkerOpts("-lsqlite3")
        }
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    sourceSets.all {
        languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutinesCore)
            implementation(libs.runtime)
            implementation(libs.kotlinx.io.core)
            implementation(libs.tor.resource.exec.tor)
            implementation(libs.tor.resource.noexec.tor)
            implementation(libs.ktor.network)
            implementation(libs.ktor.io)
            implementation(libs.ktor.client.webrtc)
            implementation(libs.coroutines.extensions)
            implementation(libs.cryptography.core)
            implementation(libs.cryptography.provider.optimal)
            implementation(libs.tomlkt)
            implementation(libs.kotlinx.serialization.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
        }
        if (enableAndroid) {
            androidMain.dependencies {
                implementation(libs.android.driver)
                implementation(libs.cryptography.provider.jdk.bc)
            }
        }
        iosMain.dependencies {
            implementation(libs.native.driver)
        }
        jvmMain.dependencies {
            implementation(libs.cryptography.provider.jdk.bc)
            // ktor-client-webrtc brings webrtc-java 0.16; this lifts it to our line. Its natives are per-OS
            // classifier jars Gradle can't pick.
            implementation("dev.onvoid.webrtc:webrtc-java:${libs.versions.webrtcJava.get()}")
            if (webrtcNativeClassifier != null) {
                runtimeOnly("dev.onvoid.webrtc:webrtc-java:${libs.versions.webrtcJava.get()}:$webrtcNativeClassifier")
            }
            implementation(libs.sqlite.driver)
            implementation(libs.sqlite.jdbc)
            implementation(libs.java.keyring)
            // GLib's main loop for Wayland screen capture (GlibMainLoop).
            implementation(libs.jna)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
        }
    }
}

if (enableAndroid) {
    extensions.configure<com.android.build.api.dsl.LibraryExtension>("android") {
        namespace = "org.yapyap.core"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        defaultConfig {
            minSdk = libs.versions.android.minSdk.get().toInt()
        }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_11
            targetCompatibility = JavaVersion.VERSION_11
        }
    }
}

sqldelight {
    databases {
        create("YapYapDatabase") {
            packageName.set("org.yapyap.persistence")
        }
    }
}

/**
 * Opt-in slow / environment-sensitive integration tests (every Test task: jvmTest, android unit tests) (real Tor, real WebRTC stack), e.g.:
 * `./gradlew :core:jvmTest -PintegrationTests=true --rerun-tasks`
 */
val integrationTestsEnabled =
    (findProperty("integrationTests") as? String)?.equals("true", ignoreCase = true) == true

// AbstractTestTask: the JVM and Android test tasks and the Kotlin/Native (iOS) ones alike.
tasks.withType<AbstractTestTask>().configureEach {
    filter.apply {
        if (!integrationTestsEnabled) {
            excludeTestsMatching("*TorRealBackendTransportIntegrationTest")
            excludeTestsMatching("*KmpTorBackendLifecycleIntegrationTest")
            excludeTestsMatching("*WebRtcInMemorySignalingIntegrationTest")
            excludeTestsMatching("*ReachabilityProbeIntegrationTest")
            excludeTestsMatching("*DefaultRouterLiveIntegrationTest")
            excludeTestsMatching("*FileSmallPushLiveIntegrationTest")
            excludeTestsMatching("*DefaultKeyStoreJavaKeyringIntegrationTest")
            excludeTestsMatching("*JvmEncryptedDriverFactoryIntegrationTest")
            excludeTestsMatching("*OrchestratorLoopbackBootTest")
            excludeTestsMatching("*MediaTrackIntegrationTest")
            excludeTestsMatching("*CallAudioLiveIntegrationTest")
            excludeTestsMatching("*MicTestIntegrationTest")
            excludeTestsMatching("*VideoSenderTuningIntegrationTest")
        }
    }
}
