import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The headless relay (docs/modules/headless/plan.md): the core in HEADLESS_RELAY mode behind a small CLI, no GUI.
plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
    // Virtual time: runCurrent, advanceTimeBy, UnconfinedTestDispatcher.
    sourceSets.test {
        languageSettings.optIn("kotlinx.coroutines.ExperimentalCoroutinesApi")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    // A relay builds no WebRTC session, no media stack and no OS keyring (plan §2, §4, §6): their libraries and
    // natives stay off its classpath.
    implementation(project(":core")) {
        exclude(group = "dev.onvoid.webrtc")
        exclude(group = "com.github.javakeyring")
        exclude(group = "net.java.dev.jna")
    }
    implementation(libs.kotlinx.coroutinesCore)
    implementation(libs.kotlinx.io.core)
    implementation(libs.qrcode.kotlin)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutinesTest)
    testImplementation(libs.zxing.core)
}

application {
    applicationName = "yapyap-relay"
    mainClass.set("org.yapyap.headless.MainKt")
    // Sized for a 1 GB board (plan §11): starting points to measure (H9), not settled values. A relay out of heap exits
    // and its supervisor (systemd, the container runtime) restarts it.
    applicationDefaultJvmArgs = listOf(
        "-XX:+UseSerialGC",
        "-Xmx256m",
        "-XX:MaxMetaspaceSize=128m",
        "-Xss512k",
        "-XX:ReservedCodeCacheSize=64m",
        "-XX:+ExitOnOutOfMemoryError",
        "--enable-native-access=ALL-UNNAMED",
        // The invite QR is drawn in block characters: print UTF-8 whatever the locale (a container has none).
        "-Dstdout.encoding=UTF-8",
        "-Dstderr.encoding=UTF-8",
    )
}

tasks.test {
    // HomeAssistantAddOnTest runs it.
    inputs.file("packaging/home-assistant/yapyap_relay/run.sh")
}
