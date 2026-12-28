package org.yapyap.gui.session

import org.yapyap.config.ReleaseAsset
import org.yapyap.gui.platform.DesktopOs
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopUpdaterTest {
    private val dir = Files.createTempDirectory("yapyap-updater-test")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun method_followsHowTheAppWasInstalled() {
        val localAppData = dir.resolve("Local")
        fun method(os: DesktopOs, launcher: Path) = DesktopUpdater.methodFor(os, launcher, localAppData)

        assertEquals(UpdateMethod.PACKAGE_MANAGER, method(DesktopOs.Linux, Path.of("/opt/yapyap/bin/YapYap")))
        assertEquals(UpdateMethod.RELEASE_PAGE, method(DesktopOs.Linux, Path.of("/home/a/YapYap/bin/YapYap")))
        assertEquals(UpdateMethod.INSTALLER, method(DesktopOs.Windows, localAppData.resolve("YapYap/YapYap.exe")))
        assertEquals(UpdateMethod.RELEASE_PAGE, method(DesktopOs.Windows, dir.resolve("Program Files/YapYap/YapYap.exe")))
        assertEquals(UpdateMethod.DOWNLOAD, method(DesktopOs.MacOs, Path.of("/Applications/YapYap.app/Contents/MacOS/YapYap")))
    }

    @Test
    fun installedVersion_isReadFromTheImageOnDisk() {
        val launcher = dir.resolve("bin/YapYap")
        assertNull(DesktopUpdater.installedVersion(launcher))

        dir.resolve("lib/app").createDirectories().resolve("YapYap.cfg").writeText(
            "[Application]\napp.mainclass=org.yapyap.MainKt\n\n[JavaOptions]\njava-options=-Djpackage.app-version=0.4.2\njava-options=-Dyapyap.version=0.4.0-beta2\n",
        )
        assertEquals("0.4.0-beta2", DesktopUpdater.installedVersion(launcher))
    }

    @Test
    fun restart_waitsForTheOldProcess_andKeepsTheArguments() {
        if ("windows" in System.getProperty("os.name").lowercase()) return
        val result = dir.resolve("result")
        val launcher = dir.resolve("My App")
        launcher.writeText("#!/bin/sh\nprintf '%s|' \"\$@\" > '$result'\n")
        launcher.toFile().setExecutable(true)
        val old = ProcessBuilder("cat").start() // runs until its input is closed

        val started = ProcessBuilder(
            DesktopUpdater.restartCommand(old.pid(), launcher, listOf("--data-dir", "/tmp/a b")),
        ).start()
        assertFalse(started.waitFor(500, TimeUnit.MILLISECONDS))
        old.outputStream.close()

        assertTrue(started.waitFor(10, TimeUnit.SECONDS))
        assertEquals("--data-dir|/tmp/a b|", result.readText())
    }

    @Test
    fun windowsArguments_areQuotedForTheirProgram() {
        assertEquals("\"--data-dir\"", DesktopUpdater.windowsQuoted("--data-dir"))
        assertEquals("\"C:\\My Data\\\\\"", DesktopUpdater.windowsQuoted("C:\\My Data\\"))
        assertEquals("\"a\\\"b\"", DesktopUpdater.windowsQuoted("a\"b"))
    }

    @Test
    fun download_keepsOnlyTheReleasesFile() {
        val content = ByteArray(200_000) { it.toByte() }
        val source = dir.resolve("source.msi").also { it.writeBytes(content) }
        val digest = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
        val progress = mutableListOf<Int>()

        val file = DesktopUpdater.download(ReleaseAsset(source.toUri().toString(), digest), dir, progress::add)
        assertContentEquals(content, file.readBytes())
        assertEquals(100, progress.last())

        assertFailsWith<IOException> {
            DesktopUpdater.download(ReleaseAsset(source.toUri().toString(), "00".repeat(32)), dir) {}
        }
        assertFalse(file.exists())
    }
}
