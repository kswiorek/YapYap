package org.yapyap.gui.screens.settings

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class FirebaseFilesBuildTest {
    @Test
    fun androidPackage_matchesTheAndroidAppsApplicationId() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "androidApp/build.gradle.kts").isFile }
            ?: error("Cannot locate androidApp/build.gradle.kts")
        val gradle = File(root, "androidApp/build.gradle.kts").readText()
        val applicationId = Regex("""applicationId\s*=\s*"([^"]+)"""")
            .find(gradle)?.groupValues?.get(1)

        assertEquals(applicationId, FirebaseFiles.ANDROID_PACKAGE)
    }
}
