import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.FilterConfiguration.FilterType
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult

// The Android app: entry activity, manifest, launcher resources and packaging. The GUI and its Android actuals live
// in :composeApp, a multiplatform library (AGP 9 keeps application modules out of multiplatform ones).
plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

val appVersion = providers.gradleProperty("appVersion").get()

// Each build counts up: 1.2.3 is 1020399 and its beta 4 is 1020304 (settings.gradle.kts). Times ten, which leaves the
// last digit to the ABI (see the splits).
val releaseNumber = (gradle.extra["appReleaseNumbers"] as String).split('.').map(String::toInt)
    .let { (major, minor, patch) -> (major * 10_000 + minor * 100 + patch) * 100 + gradle.extra["appBuildNumber"] as Int }

// The ABIs the APKs carry, each with the versionCode digit of its own APK. The universal APK has 0, so where an
// installer picks among a release's APKs (F-Droid takes the highest versionCode a device can run) it takes the one
// built for the device.
val abiDigits = mapOf("arm64-v8a" to 1, "x86_64" to 2)

// Whether the release APKs install their own updates: those of a GitHub release do, in both flavors. A store's build
// (-PupdateCheck=false) has neither the code nor the permission, which Google Play forbids for this. A debug build has
// another package id, so no release's APK could replace it.
val updatesItself = providers.gradleProperty("updateCheck").map(String::toBooleanStrict).get()

// The release key, never in the repository: from ~/.gradle/gradle.properties, or the environment as
// ORG_GRADLE_PROJECT_<name>. Without it the release APKs come out unsigned, as F-Droid builds them.
val releaseStoreFile = providers.gradleProperty("yapyapStoreFile")

android {
    namespace = "org.yapyap"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "org.yapyap"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = releaseNumber * 10
        versionName = appVersion
        // Without it the universal APK would take every ABI the libraries ship (armeabi-v7a and x86 too).
        ndk {
            abiFilters += abiDigits.keys
        }
    }
    // One APK per ABI and a universal one with both.
    splits {
        abi {
            isEnable = true
            reset()
            include(*abiDigits.keys.toTypedArray())
            isUniversalApk = true
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // Tor runs as a child process (kmp-tor exec): Android executes only files in nativeLibraryDir, so the
        // native libraries must be extracted there at install instead of staying inside the APK.
        jniLibs {
            useLegacyPackaging = true
        }
    }
    // No dependency list in the APK's signing block: it is encrypted to Google's key, so nobody else can read it, and
    // F-Droid refuses it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    signingConfigs {
        if (releaseStoreFile.isPresent) {
            create("release") {
                storeFile = file(releaseStoreFile.get())
                storePassword = providers.gradleProperty("yapyapStorePassword").get()
                keyAlias = providers.gradleProperty("yapyapKeyAlias").get()
                keyPassword = providers.gradleProperty("yapyapKeyPassword").get()
            }
        }
    }
    // How the app is distributed, which decides how a push wakes it (docs/modules/mobile/push-notifications.md, Settled
    // Decision 6). Both flavors are the same app (org.yapyap) with UnifiedPush; only play has FCM, through Google Play
    // services. foss carries no Google services at all (checkFossDependencies).
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
        }
        create("foss") {
            dimension = "distribution"
        }
    }
    buildTypes {
        // Its own package id, so it installs beside the release app (other key, other data) instead of replacing it.
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        getByName("release") {
            // R8: shrinks, optimizes and obfuscates; what it cannot see is kept in proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

val checkInstallPermission = tasks.register("checkInstallPermission") {
    description = "Fails when a release APK may install packages in a store's build, or may not in a GitHub release's."
    group = "verification"
}

androidComponents {
    onVariants { variant ->
        val installsUpdates = updatesItself && variant.buildType == "release"
        variant.sources.kotlin?.addStaticSourceDirectory("src/${if (installsUpdates) "selfUpdate" else "releasePageUpdate"}/kotlin")
        if (installsUpdates) variant.sources.manifests.addStaticManifestFile("src/selfUpdate/AndroidManifest.xml")
        if (variant.buildType == "release") {
            val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
            val name = variant.name
            checkInstallPermission.configure {
                inputs.file(manifest)
                doLast {
                    val asks = "android.permission.REQUEST_INSTALL_PACKAGES" in manifest.get().asFile.readText()
                    if (asks != installsUpdates) {
                        throw GradleException("$name: may install packages is $asks, updateCheck is $installsUpdates")
                    }
                }
            }
        }
        variant.outputs.forEach { output ->
            val abi = output.filters.singleOrNull { it.filterType == FilterType.ABI } ?: return@forEach
            if (variant.buildType == "release") {
                output.versionCode.set(releaseNumber * 10 + abiDigits.getValue(abi.identifier))
            } else {
                // A debug build is installed by adb: the universal APK alone.
                output.enabled.set(false)
            }
        }
    }
}

dependencies {
    implementation(projects.composeApp)
    implementation(projects.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.runtime)
    implementation(libs.compose.uiToolingPreview)
    debugImplementation(libs.compose.uiTooling)
    "playImplementation"(libs.firebase.messaging)
    "playImplementation"(libs.play.services.basement)
    "playImplementation"(libs.play.services.tasks)
}

// The foss flavor is for devices without Google Play services and for F-Droid: nothing of Google's services may reach
// its APK, through this module or any library under it. Checked on the resolved release classpath, so a dependency
// added anywhere (a composeApp or core library pulling in Play services) fails the build rather than the F-Droid scan.
// The resolved graph, not its artifacts: composeApp's AGP artifact variants are ambiguous without an artifact type.
val fossRuntimeModules = provider { configurations.getByName("fossReleaseRuntimeClasspath") }
    .flatMap { it.incoming.resolutionResult.rootComponent }
    .map { root ->
        val seen = mutableSetOf<ResolvedComponentResult>()
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val component = pending.removeFirst()
            if (!seen.add(component)) continue
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { pending += it.selected }
        }
        seen.mapNotNull { it.id as? ModuleComponentIdentifier }.map { "${it.group}:${it.module}" }.sorted()
    }
val checkFossDependencies = tasks.register("checkFossDependencies") {
    description = "Fails when the foss release classpath holds a Google services library (Firebase, Play services)."
    group = "verification"
    val modules = fossRuntimeModules
    val googleServiceGroups = setOf("com.google.firebase", "com.google.android.gms", "com.google.android.datatransport")
    inputs.property("modules", modules)
    doLast {
        val found = modules.get().filter { it.substringBefore(':') in googleServiceGroups }
        if (found.isNotEmpty()) {
            throw GradleException("The foss flavor must not carry Google services: " + found.joinToString(", "))
        }
    }
}

tasks.named("check") {
    dependsOn(checkFossDependencies, checkInstallPermission)
}
