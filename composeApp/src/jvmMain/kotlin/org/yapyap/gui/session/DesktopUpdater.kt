package org.yapyap.gui.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.yapyap.config.ReleaseAsset
import org.yapyap.gui.platform.LAUNCHER_STAGE_VARIABLE
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readLines
import org.yapyap.gui.platform.DesktopOs

/** Where the RPM installs the app; the portable image runs from anywhere else. */
private val RPM_DIRECTORY: Path = Path.of("/opt/yapyap")

/** The app's version among the launcher's options (composeApp/build.gradle.kts). */
private const val VERSION_PROPERTY = "yapyap.version"
private const val VERSION_OPTION = "-D$VERSION_PROPERTY="

private const val DOWNLOAD_TIMEOUT_MILLIS = 30_000

/**
 * The packaged desktop app's updates (docs/modules/updates.md §4.2, §4.3, §4.5). [launcher] is the app's own executable and
 * [runningVersion] its version, both from the launcher; [args] are this run's, which a restart keeps.
 * [exitThen] stops the node, runs its argument and ends the process.
 */
internal class DesktopUpdater(
    override val method: UpdateMethod,
    private val launcher: Path,
    private val runningVersion: String,
    private val args: List<String>,
    private val exitThen: (() -> Unit) -> Unit,
    override val packages: PackageUpdates? = null,
) : AppUpdater {

    override suspend fun installedOverRunning(): String? = runInterruptible(Dispatchers.IO) {
        installedVersion(launcher)?.takeIf { it != runningVersion }
    }

    override fun restart() = exitThen { start(restartCommand(ProcessHandle.current().pid(), launcher, args)) }

    override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit) {
        val installer = runInterruptible(Dispatchers.IO) {
            val directory = Files.createTempDirectory("yapyap-update")
            try {
                download(asset, directory, onProgress)
            } catch (e: Exception) {
                directory.toFile().deleteRecursively()
                throw e
            }
        }
        exitThen {
            val script = installer.resolveSibling("update.cmd")
            Files.writeString(script, INSTALL_SCRIPT)
            start(
                listOf("cmd.exe", "/c", script.toString()),
                mapOf(
                    "YAPYAP_PID" to ProcessHandle.current().pid().toString(),
                    "YAPYAP_INSTALLER" to installer.toString(),
                    "YAPYAP_UPDATE_DIRECTORY" to installer.parent.toString(),
                    "YAPYAP_LAUNCHER" to launcher.toString(),
                    "YAPYAP_ARGS" to args.joinToString(" ", transform = ::windowsQuoted),
                ),
            )
        }
    }

    private fun start(command: List<String>, environment: Map<String, String> = emptyMap()) {
        ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply {
                environment().remove(LAUNCHER_STAGE_VARIABLE)
                environment().putAll(environment)
            }
            .start()
    }

    companion object {
        /**
         * Waits for this process to be gone (its files are in use until then; a minute at most, and one second more for
         * the launcher around it), installs, starts the app again as it was started whether or not the installer
         * succeeded, and deletes the download and itself. The paths come through the environment, so none needs quoting
         * here; `ping` is the one wait that needs no console.
         */
        internal val INSTALL_SCRIPT = listOf(
            "@echo off",
            "set /a tries=0",
            ":wait",
            "ping -n 2 127.0.0.1 >nul",
            "set /a tries+=1",
            "if %tries% geq 60 goto install",
            "\"%SystemRoot%\\System32\\tasklist.exe\" /fi \"PID eq %YAPYAP_PID%\" /nh | " +
                    "\"%SystemRoot%\\System32\\find.exe\" \"%YAPYAP_PID%\" >nul && goto wait",
            ":install",
            "ping -n 2 127.0.0.1 >nul",
            "start \"\" /wait msiexec /i \"%YAPYAP_INSTALLER%\" /passive",
            "start \"\" \"%YAPYAP_LAUNCHER%\" %YAPYAP_ARGS%",
            // One line: cmd reads the next only after this directory, the script in it included, is gone.
            "rd /s /q \"%YAPYAP_UPDATE_DIRECTORY%\" & exit",
        ).joinToString("\r\n", postfix = "\r\n")

        /**
         * Starts [launcher] with [args] once process [pid] is gone (20 seconds at most): until then it holds the data
         * directory, which the new process would find in use. The app restarts itself only where the RPM installed it.
         */
        internal fun restartCommand(pid: Long, launcher: Path, args: List<String>): List<String> = listOf(
            "/bin/sh", "-c",
            "i=0; while kill -0 $pid 2>/dev/null && [ \$i -lt 100 ]; do sleep 0.2; i=\$((i+1)); done; exec \"\$0\" \"\$@\"",
            launcher.toString(),
        ) + args

        /** [arg] quoted as Windows programs split their command line: backslashes count only before a quote. */
        internal fun windowsQuoted(arg: String): String =
            "\"" + arg.replace(Regex("""(\\*)"""")) { it.groupValues[1].repeat(2) + "\\\"" }
                .replace(Regex("""\\+$""")) { it.value.repeat(2) } + "\""

        /** This process's updater, or [AppUpdater.None] when jpackage's launcher did not start it (`gradlew run`). */
        fun ofThisProcess(args: List<String>, exitThen: (() -> Unit) -> Unit): AppUpdater {
            val launcher = System.getProperty("jpackage.app-path")?.let(Path::of) ?: return AppUpdater.None
            val version = System.getProperty(VERSION_PROPERTY) ?: return AppUpdater.None
            val method = methodFor(
                DesktopOs.current,
                launcher,
                localAppData = System.getenv("LOCALAPPDATA")?.let(Path::of),
            )
            val packages = if (method == UpdateMethod.PACKAGE_MANAGER) LinuxPackageUpdates.ofThisSystem() else null
            return DesktopUpdater(
                if (packages != null) UpdateMethod.PACKAGE_MANAGER_PROMPT else method,
                launcher, version, args, exitThen, packages,
            )
        }

        /**
         * The RPM and the per-user MSI each update in their own way. A portable image, and an MSI of a release that
         * still installed for the whole machine, go to the release's page.
         */
        internal fun methodFor(os: DesktopOs, launcher: Path, localAppData: Path?): UpdateMethod {
            return when {
                os == DesktopOs.MacOs -> UpdateMethod.DOWNLOAD
                launcher.startsWith(RPM_DIRECTORY) -> UpdateMethod.PACKAGE_MANAGER
                os == DesktopOs.Windows && localAppData != null && launcher.startsWith(localAppData.resolve("YapYap")) ->
                    UpdateMethod.INSTALLER

                else -> UpdateMethod.RELEASE_PAGE
            }
        }

        /** The version the image around [launcher] has on disk now, from its launcher's own configuration. */
        internal fun installedVersion(launcher: Path): String? {
            val config = launcher.resolveSibling("../lib/app/${launcher.name}.cfg").normalize()
            if (!config.exists()) return null
            return config.readLines().firstOrNull { VERSION_OPTION in it }?.substringAfter(VERSION_OPTION)?.trim()
        }

        /** Downloads [asset] into [directory]; throws unless its digest is the release's. */
        internal fun download(asset: ReleaseAsset, directory: Path, onProgress: (Int) -> Unit): Path {
            val target = directory.resolve("YapYap.msi")
            val digest = MessageDigest.getInstance("SHA-256")
            val connection = URI(asset.url).toURL().openConnection()
            connection.connectTimeout = DOWNLOAD_TIMEOUT_MILLIS
            connection.readTimeout = DOWNLOAD_TIMEOUT_MILLIS
            if (connection is HttpURLConnection && connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${connection.responseCode}")
            }
            val size = connection.contentLengthLong
            connection.getInputStream().use { input ->
                Files.newOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        total += read
                        if (size > 0) onProgress((total * 100 / size).toInt())
                    }
                }
            }
            if (digest.digest().toHexString() != asset.sha256) {
                Files.delete(target)
                throw IOException("The download is not the file the release names")
            }
            return target
        }
    }
}
