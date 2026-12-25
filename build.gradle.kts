plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.composeHotReload) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinJvm) apply false
    // Puts LibTor.xcframework, which iosApp embeds, into build/kmp-tor-resource.
    alias(libs.plugins.kmpTorResourceFrameworks)
}

// JNI/JNA natives loaded by Skiko and SQLite JDBC use System.load; JDK 25 warns unless native access is enabled.
subprojects {
    tasks.withType<Test>().configureEach {
        jvmArgs("--enable-native-access=ALL-UNNAMED")
    }
}