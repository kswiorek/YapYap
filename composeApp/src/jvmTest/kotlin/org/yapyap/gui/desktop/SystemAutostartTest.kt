package org.yapyap.gui.desktop

import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SystemAutostartTest {
    private val home: Path = Files.createTempDirectory("yy-home")
    private val desktopEntry = home.resolve("autostart/yapyap-YapYap.desktop")

    @AfterTest
    fun cleanUp() {
        home.toFile().deleteRecursively()
    }

    private fun xdg(launcher: String = "/opt/yapyap/bin/YapYap") = XdgAutostart(home, Path.of(launcher))

    @Test
    fun xdg_writtenAndRemoved_isOnBetween() {
        assertFalse(xdg().isOn())
        xdg().write()
        assertTrue(xdg().isOn())
        val launcher = XdgAutostart.quotedForExec(Path.of("/opt/yapyap/bin/YapYap").toString())
        assertContains(desktopEntry.readLines(), "Exec=$launcher --hidden")
        xdg().remove()
        assertFalse(xdg().isOn())
        xdg().remove()
    }

    @Test
    fun xdg_switchedOffByTheDesktop_isOffUntilWrittenAgain() {
        for (line in listOf("Hidden=true", "X-GNOME-Autostart-enabled=false", "Hidden = True")) {
            xdg().write()
            desktopEntry.writeText(desktopEntry.readText() + line + "\n")
            assertFalse(xdg().isOn(), line)
            xdg().write()
            assertTrue(xdg().isOn(), line)
        }
    }

    @Test
    fun quotedForExec_specialCharacters_areEscapedForTheArgumentAndTheFile() {
        assertEquals("\"/home/a b/50%% \\\\\$x/YapYap\"", XdgAutostart.quotedForExec("/home/a b/50% \$x/YapYap"))
    }

    @Test
    fun launchAgent_writtenAndRemoved_opensTheBundleHidden() {
        val agent = assertNotNull(launchAgentFor(home, Path.of("/Applications/A & B/YapYap.app/Contents/MacOS/YapYap")))
        assertFalse(agent.isOn())
        agent.write()
        assertTrue(agent.isOn())
        val plist = home.resolve("Library/LaunchAgents/org.yapyap.YapYap.plist")
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        val arguments = plist.inputStream().use { factory.newDocumentBuilder().parse(it) }.getElementsByTagName("array").item(0)
        val texts = (0 until arguments.childNodes.length).map { arguments.childNodes.item(it).textContent.trim() }
        assertEquals(
            listOf("/usr/bin/open", "-a", Path.of("/Applications/A & B/YapYap.app").toString(), "--args", "--hidden"),
            texts.filter { it.isNotEmpty() },
        )
        agent.remove()
        assertFalse(plist.exists())
    }

    @Test
    fun launchAgent_fromADiskImageOrQuarantine_isNotOffered() {
        assertNull(launchAgentFor(home, Path.of("/Volumes/YapYap/YapYap.app/Contents/MacOS/YapYap")))
        assertNull(
            launchAgentFor(home, Path.of("/private/var/folders/x/T/AppTranslocation/1-2/d/YapYap.app/Contents/MacOS/YapYap")),
        )
    }
}
