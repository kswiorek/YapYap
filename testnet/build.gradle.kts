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

/**
 * A node with the core of an older version, for OlderVersionTests and OlderRoomTests: `-PolderVersion=v0.4.2-beta2`, a
 * tag of this repository. It is built in a copy of that version, whose node gets the video commands (`older`).
 */
val olderVersion = findProperty("olderVersion") as? String
val olderSources = layout.buildDirectory.dir("older")

val olderSourcesCopy = tasks.register<Exec>("olderSources") {
    description = "Copies the sources of the older version."
    val target = olderSources.get().asFile.path
    commandLine(
        "sh", "-ec",
        "rm -rf \"$2/core\" \"$2/testnet/src\" && mkdir -p \"$2\" && git archive \"$1\" | tar -x -C \"$2\"" +
                " && cp $3/TestNode.kt $3/MovingScreen.kt testnet/older/VideoCommands.kt \"$2/$3\"",
        "sh", olderVersion.orEmpty(), target, "testnet/src/main/kotlin/org/yapyap/testnet",
    )
    workingDir = rootDir
}

val olderNode = tasks.register<Exec>("olderNode") {
    description = "Builds the older version's node."
    dependsOn(olderSourcesCopy)
    workingDir(olderSources)
    commandLine("sh", "gradlew", ":testnet:installDist", "-PenableAndroid=false", "--console=plain", "--quiet")
}

val olderImageContext = tasks.register<Sync>("olderImageContext") {
    description = "Collects what the older version's image is built from."
    dependsOn(olderNode)
    into(layout.buildDirectory.dir("older-image-context"))
    from("containers")
    from(olderSources.map { it.dir("testnet/build/install/yapyap-testnode") }) { into("node") }
}

val olderNodeImage = tasks.register<Exec>("olderNodeImage") {
    description = "Builds the sandbox's image of the older version."
    dependsOn(olderImageContext, releasedRelayImage)
    commandLine(
        "podman", "build", "--quiet", "--target", "node", "--tag", "yapyap-testnet-older-node",
        layout.buildDirectory.dir("older-image-context").get().asFile.path,
    )
}

tasks.test {
    enabled = testnetEnabled
    outputs.upToDateWhen { false }
    maxParallelForks = 5
    // The merged timeline of a soak's session is put together in memory.
    maxHeapSize = "1g"
    if (testnetEnabled) dependsOn(images)
    if (testnetEnabled && olderVersion != null) dependsOn(olderNodeImage)
    // OlderVersionTests are skipped without it.
    olderVersion?.let { systemProperty("testnet.olderVersion", it) }
    systemProperty("testnet.logs", layout.buildDirectory.dir("testnet-logs").get().asFile.path)
    // Only for FileSoakTest, which is skipped without a length: -PsoakMinutes=480, and -PsoakSeed to repeat a run.
    listOf("soakMinutes", "soakSeed").forEach { name -> findProperty(name)?.let { systemProperty("testnet.$name", it) } }
    testLogging {
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
    }
}
