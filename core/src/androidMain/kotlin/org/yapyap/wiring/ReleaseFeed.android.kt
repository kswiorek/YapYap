package org.yapyap.wiring

/** The processors the release workflow builds an APK for. */
private val RELEASED_ABIS = setOf("arm64-v8a", "x86_64")

/**
 * The APK of [flavor] for the first of the device's [abis], best first, that releases have one for. The flavor is part of
 * the name, so an update never brings Google's services into an app without them, or takes them out.
 */
internal fun releasePlatformOf(flavor: String, abis: List<String>): String? =
    abis.firstOrNull { it in RELEASED_ABIS }?.let { "android-$flavor-$it" }
