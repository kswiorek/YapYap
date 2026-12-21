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

include(":core")
include(":composeApp")
include(":headless")
if (enableAndroid) {
    include(":androidApp")
}