package org.yapyap.gui.session

import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DataDirJvmTest {
    @Test
    fun resolvePackagedDataDirectory_macPackaged_usesApplicationSupport() {
        assertEquals(
            Path("/Users/ada", "Library", "Application Support", "YapYap").toString(),
            resolvePackagedDataDirectory(
                packaged = true,
                home = "/Users/ada",
                macOs = true,
            ),
        )
    }

    @Test
    fun resolvePackagedDataDirectory_macUnpackaged_isNull() {
        assertNull(
            resolvePackagedDataDirectory(
                packaged = false,
                home = "/Users/ada",
                macOs = true,
            ),
        )
    }

    @Test
    fun resolvePackagedDataDirectory_macPackagedWithoutHome_isNull() {
        assertNull(resolvePackagedDataDirectory(packaged = true, home = null, macOs = true))
    }

    @Test
    fun resolvePackagedDataDirectory_linuxPackagedWithAppDir_usesAppData() {
        assertEquals(
            Path("/opt/YapYap", "data").toString(),
            resolvePackagedDataDirectory(
                packaged = true,
                home = "/home/ada",
                macOs = false,
                appDir = "/opt/YapYap",
            ),
        )
    }

    @Test
    fun resolvePackagedDataDirectory_linuxPackagedWithoutAppDir_isNull() {
        assertNull(
            resolvePackagedDataDirectory(
                packaged = true,
                home = "/home/ada",
                macOs = false,
                appDir = null,
            ),
        )
    }
}
