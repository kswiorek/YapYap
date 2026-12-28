import java.util.Properties

rootProject.name = "YapYap"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        // Google's hosted Maven Central mirror: shared GitHub Actions egress IPs get HTTP 429 from
        // repo.maven.apache.org. Maven Central stays as the fallback for anything the mirror lacks.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

fun hasAndroidSdkConfigured(): Boolean {
    val localPropertiesFile = settingsDir.resolve("local.properties")

    if (localPropertiesFile.exists()) {
        val properties = Properties()
        localPropertiesFile.inputStream().use(properties::load)
        if (!properties.getProperty("sdk.dir").isNullOrBlank()) {
            return true
        }
    }

    return !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank() || !System.getenv("ANDROID_HOME").isNullOrBlank()
}

// Android builds need the SDK: the `enableAndroid` Gradle property decides, else a configured SDK does. Without it
// :androidApp is left out and the multiplatform modules (which read this flag) build without their Android target,
// so a clone without the SDK still builds and syncs.
val enableAndroid = providers.gradleProperty("enableAndroid")
    .map(String::toBoolean)
    .orElse(hasAndroidSdkConfigured())
    .get()
gradle.extra["enableAndroid"] = enableAndroid

// The version this build is: 1.2.3, or 1.2.3-beta4 for a beta of it, or either with -nightly20270131 for that day's build
// of what came after it (docs/modules/updates.md §4.1). Its parts are for the packages whose format takes numbers only, which
// must rank a beta below its release: the numbers, a build number of the beta's own or 99 for the release, and the
// nightly's date, empty for any other build.
val appVersion = providers.gradleProperty("appVersion").get()
val appVersionMatch = Regex("""(\d{1,2}\.\d{1,2}\.\d{1,2})(?:-beta([1-9]\d?))?(?:-nightly(20\d{6}))?""").matchEntire(appVersion)
    ?.takeIf { it.groupValues[2] != "99" }
    ?: error("appVersion must be major.minor.patch, each 0-99, or that and -beta1 to -beta98, with -nightlyYYYYMMDD after either: $appVersion")
gradle.extra["appReleaseNumbers"] = appVersionMatch.groupValues[1]
gradle.extra["appBuildNumber"] = appVersionMatch.groupValues[2].ifEmpty { "99" }.toInt()
gradle.extra["appNightlyDate"] = appVersionMatch.groupValues[3]

include(":core")
include(":composeApp")
include(":headless")
include(":testnet")
if (enableAndroid) {
    include(":androidApp")
}