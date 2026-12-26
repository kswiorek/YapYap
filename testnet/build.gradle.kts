import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The sandbox (docs/modules/testnet.md): real nodes in containers on a private Tor network. `main` is the desktop node the
// containers run, driven over HTTP instead of a GUI; `test` starts the containers and holds the scenarios.
plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutinesCore)
    implementation(libs.kotlinx.io.core)
    testImplementation(libs.kotlin.test)
}

application {
    applicationName = "yapyap-testnode"
    mainClass.set("org.yapyap.testnet.TestNodeKt")
}

/** Scenarios take minutes and need podman: `./gradlew :testnet:test -Ptestnet=true`, never part of a normal build. */
val testnetEnabled = (findProperty("testnet") as? String).toBoolean()

val imageContext = tasks.register<Sync>("imageContext") {
    description = "Collects what the sandbox's images are built from."
    into(layout.buildDirectory.dir("image-context"))
    from("containers")
    from(tasks.named("installDist")) { into("node") }
    from(project(":headless").tasks.named("installDist")) { into("relay") }
}

/** The relay's own image, exactly as it is released (headless/packaging/Containerfile). */
val releasedRelayImage = tasks.register<Exec>("releasedRelayImage") {
    description = "Builds the relay's released image."
    dependsOn(imageContext)
    val context = layout.buildDirectory.dir("image-context/relay")
    commandLine(
        "podman", "build", "--quiet", "--tag", "yapyap-testnet-relay-base",
        "--file", rootProject.file("headless/packaging/Containerfile").path, context.get().asFile.path,
    )
}

val images = listOf("tor", "node", "relay").map { target ->
    tasks.register<Exec>("${target}Image") {
        description = "Builds the sandbox's $target image."
        dependsOn(imageContext, releasedRelayImage)
        val context = layout.buildDirectory.dir("image-context")
        commandLine(
            "podman", "build", "--quiet", "--target", target, "--tag", "yapyap-testnet-$target", context.get().asFile.path,
        )
    }
}

tasks.test {
    enabled = testnetEnabled
    outputs.upToDateWhen { false }
    maxParallelForks = 5
    // The merged timeline of a soak's session is put together in memory.
    maxHeapSize = "1g"
    if (testnetEnabled) dependsOn(images)
    systemProperty("testnet.logs", layout.buildDirectory.dir("testnet-logs").get().asFile.path)
    // Only for FileSoakTest, which is skipped without a length: -PsoakMinutes=480, and -PsoakSeed to repeat a run.
    listOf("soakMinutes", "soakSeed").forEach { name -> findProperty(name)?.let { systemProperty("testnet.$name", it) } }
    testLogging {
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
    }
}
