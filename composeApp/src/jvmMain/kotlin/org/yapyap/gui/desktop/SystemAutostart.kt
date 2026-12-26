package org.yapyap.gui.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yapyap.gui.platform.Autostart
import org.yapyap.gui.session.DesktopUpdater
import org.yapyap.gui.session.HIDDEN_FLAG
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/** Where one system keeps the programs it starts at login; blocking, and throws when it cannot be read or written. */
internal interface AutostartEntry {
    fun isOn(): Boolean
    fun write()
    fun remove()
}

/** [Autostart] through this system's own [entry], so the system's settings and ours show the same state. */
class SystemAutostart internal constructor(private val entry: AutostartEntry) : Autostart {
    override suspend fun isOn(): Boolean = withContext(Dispatchers.IO) { entry.isOn() }

    override suspend fun set(on: Boolean) = withContext(Dispatchers.IO) { if (on) entry.write() else entry.remove() }

    companion object {
        /** Null when there is no installed app to start: under Gradle, or run from a macOS disk image. */
        fun ofThisProcess(): SystemAutostart? {
            val launcher = System.getProperty("jpackage.app-path")?.let(Path::of) ?: return null
            val home = Path.of(System.getProperty("user.home"))
            val os = System.getProperty("os.name").orEmpty()
            val entry = when {
                os.startsWith("Linux") -> {
                    val config = System.getenv("XDG_CONFIG_HOME")?.let(Path::of)?.takeIf { it.isAbsolute }
                    XdgAutostart(config ?: home.resolve(".config"), launcher)
                }

                os.startsWith("Windows") -> WindowsRunKey(launcher)
                os.startsWith("Mac") -> launchAgentFor(home, launcher)
                else -> null
            }
            return entry?.let(::SystemAutostart)
        }
    }
}

/**
 * A desktop entry in the XDG autostart directory under [config], which every Linux desktop reads at login. `TryExec` makes
 * it skip the entry once the app is uninstalled.
 */
internal class XdgAutostart(config: Path, private val launcher: Path) : AutostartEntry {
    private val file: Path = config.resolve("autostart/yapyap-YapYap.desktop")

    /** A desktop's own settings may switch an entry off in place. */
    override fun isOn(): Boolean {
        if (!file.exists()) return false
        val lines = file.readLines().map { it.replace(" ", "").lowercase() }
        return "hidden=true" !in lines && "x-gnome-autostart-enabled=false" !in lines
    }

    override fun write() {
        file.parent.createDirectories()
        file.writeText(
            """
            [Desktop Entry]
            Type=Application
            Name=YapYap
            TryExec=${launcher.toString().replace("\\", "\\\\")}
            Exec=${quotedForExec(launcher.toString())} $HIDDEN_FLAG
            Icon=yapyap-YapYap
            Terminal=false
            """.trimIndent() + "\n",
        )
    }

    override fun remove() {
        file.deleteIfExists()
    }

    companion object {
        /** [path] as one argument of an `Exec` line: quoted, then escaped again as every value of the file is. */
        fun quotedForExec(path: String): String =
            "\"" + path.replace(Regex("""["`$\\]""")) { "\\" + it.value }.replace("\\", "\\\\").replace("%", "%%") + "\""
    }
}

/**
 * A launch agent for the current user. It opens the app through Launch Services, as a click on it does, so that macOS
 * sees the app itself and not a program of the agent's (the Keychain and the Dock go by that). macOS lists it under
 * Login Items and may be told there not to run it, which it tells no app.
 */
internal class LaunchAgent(home: Path, private val app: Path) : AutostartEntry {
    private val file: Path = home.resolve("Library/LaunchAgents/$BUNDLE_ID.plist")

    override fun isOn(): Boolean = file.exists()

    override fun write() {
        file.parent.createDirectories()
        file.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>Label</key>
                <string>$BUNDLE_ID</string>
                <key>AssociatedBundleIdentifiers</key>
                <string>$BUNDLE_ID</string>
                <key>ProgramArguments</key>
                <array>
                    <string>/usr/bin/open</string>
                    <string>-a</string>
                    <string>${xmlEscaped(app.toString())}</string>
                    <string>--args</string>
                    <string>$HIDDEN_FLAG</string>
                </array>
                <key>RunAtLoad</key>
                <true/>
                <key>LimitLoadToSessionType</key>
                <string>Aqua</string>
            </dict>
            </plist>
            """.trimIndent() + "\n",
        )
    }

    override fun remove() {
        file.deleteIfExists()
    }

    private fun xmlEscaped(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private companion object {
        const val BUNDLE_ID = "org.yapyap.YapYap"
    }
}

/**
 * The agent for the app bundle around [launcher] (`YapYap.app/Contents/MacOS/YapYap`); null when the bundle is on a disk
 * image, or where macOS runs a downloaded app from until it is moved: neither path is there at the next login.
 */
internal fun launchAgentFor(home: Path, launcher: Path): LaunchAgent? {
    val app = launcher.parent?.parent?.parent ?: return null
    val passing = app.startsWith("/Volumes") || app.any { it.toString() == "AppTranslocation" }
    return if (passing) null else LaunchAgent(home, app)
}

@Suppress("FunctionName")
interface RegistryAdvapi32 : StdCallLibrary {
    fun RegSetKeyValueW(key: Pointer, subKey: WString, name: WString, type: Int, data: ByteArray, size: Int): Int

    fun RegGetValueW(
        key: Pointer,
        subKey: WString,
        name: WString,
        flags: Int,
        type: IntByReference?,
        data: ByteArray?,
        size: IntByReference,
    ): Int

    fun RegDeleteKeyValueW(key: Pointer, subKey: WString, name: WString): Int
}

/** The current user's `Run` key, which Windows starts at login; Task Manager's Startup page switches a value of it off. */
internal class WindowsRunKey(private val launcher: Path) : AutostartEntry {
    private val registry = Native.load("advapi32", RegistryAdvapi32::class.java)

    override fun isOn(): Boolean {
        if (read(RUN) == null) return false
        // Task Manager's verdict: an odd first byte is "disabled", and no value is "never asked".
        val approved = read(APPROVED) ?: return true
        return approved.isEmpty() || approved[0].toInt() and 1 == 0
    }

    override fun write() {
        delete(APPROVED)
        val command = "${DesktopUpdater.windowsQuoted(launcher.toString())} $HIDDEN_FLAG"
        val data = (command + Char(0)).toByteArray(Charsets.UTF_16LE)
        check("write", registry.RegSetKeyValueW(CURRENT_USER, RUN, VALUE, REG_SZ, data, data.size))
    }

    override fun remove() = delete(RUN)

    /** The value's bytes in [key], or null without one. */
    private fun read(key: WString): ByteArray? {
        val size = IntByReference()
        val found = registry.RegGetValueW(CURRENT_USER, key, VALUE, RRF_RT_ANY, null, null, size)
        if (found == ERROR_FILE_NOT_FOUND) return null
        check("read", found)
        val data = ByteArray(size.value)
        check("read", registry.RegGetValueW(CURRENT_USER, key, VALUE, RRF_RT_ANY, null, data, size))
        return data.copyOf(size.value)
    }

    private fun delete(key: WString) {
        val result = registry.RegDeleteKeyValueW(CURRENT_USER, key, VALUE)
        if (result != ERROR_FILE_NOT_FOUND) check("delete", result)
    }

    private fun check(action: String, result: Int) {
        if (result != 0) throw IOException("Could not $action the startup value: Windows error $result")
    }

    private companion object {
        /** `HKEY_CURRENT_USER`, a sign-extended 32-bit constant. */
        val CURRENT_USER: Pointer = Pointer.createConstant(0x80000001L.toInt().toLong())
        val RUN = WString("""Software\Microsoft\Windows\CurrentVersion\Run""")
        val APPROVED = WString("""Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run""")
        val VALUE = WString("YapYap")
        const val REG_SZ = 1
        const val RRF_RT_ANY = 0xFFFF
        const val ERROR_FILE_NOT_FOUND = 2
    }
}
