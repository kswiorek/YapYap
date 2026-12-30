import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    id("app.cash.sqldelight") version "2.3.2"
    kotlin("plugin.serialization") version "2.3.20"
}

// Set by settings.gradle.kts: the Android target needs the SDK.
val enableAndroid = gradle.extra["enableAndroid"] as Boolean

// sqlite-driver transitively pulls org.xerial:sqlite-jdbc, but we ship the
// io.github.willena fork instead (libs.sqlite.jdbc). Two jars with the same
// org.sqlite classes on the classpath makes DriverManager pick one depending
// on classpath order, so keep exactly one.
configurations.configureEach {
    exclude(group = "org.xerial", module = "sqlite-jdbc")
}

if (enableAndroid) {
    apply(plugin = "com.android.kotlin.multiplatform.library")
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

/** Writes the values this build carries into the core: its version, and whether it checks for new releases. */
abstract class GenerateBuildInfo : DefaultTask() {
    @get:Input
    abstract val appVersion: Property<String>

    @get:Input
    abstract val updateCheck: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val file = outputDir.get().asFile.resolve("org/yapyap/wiring/BuildInfo.kt")
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package org.yapyap.wiring
            |
            |/** What this build was made with (core/build.gradle.kts writes it from the Gradle properties). */
            |internal object BuildInfo {
            |    /** `appVersion`: the release this build is (1.2.3), or the beta of it (1.2.3-beta4). */
            |    const val VERSION: String = "${appVersion.get()}"
            |
            |    /** `updateCheck`: false in a build whose store updates it (F-Droid), which then never asks for releases. */
            |    val updateCheck: Boolean = ${updateCheck.get()}
            |}
            |
            """.trimMargin(),
        )
    }
}

/** The frameworks the Xcode project links into the app (iosApp/NativeFrameworks), fetched for the iOS test binaries. */
val iosPackages = rootDir.resolve("iosApp/build/spm")
val fetchIosPackages = tasks.register<Exec>("fetchIosPackages") {
    workingDir = rootDir
    commandLine(
        "xcodebuild", "-resolvePackageDependencies",
        "-project", "iosApp/iosApp.xcodeproj",
        "-clonedSourcePackagesDirPath", iosPackages.path,
    )
    inputs.file(rootDir.resolve("iosApp/NativeFrameworks/Package.swift"))
    outputs.dir(iosPackages.resolve("artifacts"))
}

val generateBuildInfo = tasks.register<GenerateBuildInfo>("generateBuildInfo") {
    appVersion = providers.gradleProperty("appVersion")
    updateCheck = providers.gradleProperty("updateCheck").map(String::toBooleanStrict)
    outputDir = layout.buildDirectory.dir("generated/buildInfo/kotlin")
}

kotlin {
    // Strict explicit API mode: SQLDelight 2.x generates explicit modifiers, so generated
    // sources comply. The GUI boundary itself is enforced by PublicApiSurfaceTest (fails CI).
    explicitApi()
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    // jvmCommonMain (below) is wired by hand, which turns the default hierarchy off unless it is applied explicitly.
    applyDefaultHierarchyTemplate()
    if (enableAndroid) {
        extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "org.yapyap.core"
            compileSdk = libs.versions.android.compileSdk.get().toInt()
            minSdk = libs.versions.android.minSdk.get().toInt()
            withHostTest {}
            // The keyring and the encrypted database need the device's Keystore and SQLCipher natives.
            withDeviceTest {
                instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
            }
        }
    }

    // The calls into WebRTC that Kotlin cannot make itself (src/nativeInterop/cinterop).
    listOf(iosArm64(), iosSimulatorArm64(), iosX64()).forEach { target ->
        target.compilations.getByName("main").cinterops.create("webrtcbridge")
    }
    // iosX64 is for the tests on an Intel Mac's simulator: the GUI has a dependency without it.
    listOf(iosSimulatorArm64(), iosX64()).forEach { simulator ->
        simulator.binaries.withType<TestExecutable>().configureEach {
            // The app gets both frameworks from Xcode, a test binary from here. Never the system's SQLite, which
            // ignores the database's key without an error.
            listOf("WebRTC", "SQLCipher").forEach { framework ->
                val slice = iosPackages.resolve(
                    "artifacts/nativeframeworks/$framework/$framework.xcframework/ios-arm64_x86_64-simulator",
                )
                linkerOpts("-F$slice", "-framework", framework, "-rpath", slice.path)
            }
            linkTaskProvider.configure { dependsOn(fetchIosPackages) }
        }
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    sourceSets.all {
        languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
        // Virtual time: runCurrent, advanceTimeBy, UnconfinedTestDispatcher.
        if (name.endsWith("Test")) languageSettings.optIn("kotlinx.coroutines.ExperimentalCoroutinesApi")
    }

    sourceSets {
        // What runs on both JVMs, the desktop's and Android's (java.nio, java.net, java.time).
        val jvmCommonMain = create("jvmCommonMain") {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmCommonMain)
        if (enableAndroid) {
            androidMain.get().dependsOn(jvmCommonMain)
        }
        jvmCommonMain.dependencies {
            // The push senders' HTTP engine: the one that lets us check the address a WebPush endpoint resolves to.
            implementation(libs.ktor.client.okhttp)
        }
        commonMain {
            kotlin.srcDir(generateBuildInfo)
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutinesCore)
            implementation(libs.runtime)
            implementation(libs.kotlinx.io.core)
            implementation(libs.tor.resource.exec.tor)
            implementation(libs.tor.resource.noexec.tor)
            implementation(libs.ktor.network)
            implementation(libs.ktor.io)
            implementation(libs.ktor.client.webrtc)
            // The push gateway's HTTP senders (transport/push): FCM HTTP v1 and WebPush.
            implementation(libs.ktor.client.core)
            implementation(libs.coroutines.extensions)
            implementation(libs.cryptography.core)
            implementation(libs.cryptography.provider.optimal)
            implementation(libs.tomlkt)
            implementation(libs.kotlinx.serialization.core)
            // Google's OAuth2 and FCM JSON (transport/push) and the release feed (wiring/ReleaseFeed.kt); never the wire
            // format (guide: hand-written codecs).
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
            implementation(libs.ktor.client.mock)
        }
        if (enableAndroid) {
            androidMain.dependencies {
                implementation(libs.android.driver)
                implementation(libs.androidx.sqlite)
                implementation(libs.sqlcipher.android)
                implementation(libs.cryptography.provider.jdk.bc)
            }
            // Host tests run on the local JVM: plain SQLite through JDBC, as the desktop tests do.
            getByName("androidHostTest").dependencies {
                implementation(libs.sqlite.driver)
                implementation(libs.sqlite.jdbc)
            }
            getByName("androidDeviceTest").dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.androidx.test.runner)
            }
        }
        iosMain.dependencies {
            implementation(libs.native.driver)
            implementation(libs.ktor.client.darwin)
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

sqldelight {
    // On iOS the app links SQLCipher; the system's SQLite beside it could be the one that answers.
    linkSqlite.set(false)
    databases {
        create("YapYapDatabase") {
            packageName.set("org.yapyap.persistence")
        }
    }
}

/**
 * Opt-in slow / environment-sensitive integration tests (every Test task: jvmTest, Android host tests) (real Tor, real WebRTC stack), e.g.:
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
            excludeTestsMatching("*OrchestratorRelayLoopbackTest")
            excludeTestsMatching("*MediaTrackIntegrationTest")
            excludeTestsMatching("*CallAudioLiveIntegrationTest")
            excludeTestsMatching("*MicTestIntegrationTest")
            excludeTestsMatching("*ChosenAudioDeviceIntegrationTest")
            excludeTestsMatching("*WindowsMicrophoneIntegrationTest")
            excludeTestsMatching("*MicrophoneGainIntegrationTest")
            excludeTestsMatching("*WindowsDesktopAudioIntegrationTest")
            excludeTestsMatching("*VoiceActivityIntegrationTest")
            excludeTestsMatching("*TurnedFrameIntegrationTest")
            excludeTestsMatching("*VideoSenderTuningIntegrationTest")
            excludeTestsMatching("*StillScreenIntegrationTest")
        }
    }
}

// ArchitectureTest and PublicApiSurfaceTest read the sources themselves, including source sets the JVM tests never
// compile (androidMain, iosMain), so a change to them must rerun the tests.
tasks.named<Test>("jvmTest") {
    inputs.dir("src").withPathSensitivity(PathSensitivity.RELATIVE)
}
