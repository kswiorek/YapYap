package org.yapyap.gui.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

/** What the RPM installs for this (composeApp/packaging/linux/yapyap-updates). */
private val HELPER: Path = Path.of("/usr/libexec/yapyap-updates")
private val PKEXEC: Path = Path.of("/usr/bin/pkexec")

/** The helper writes it, as does a user who adds the repository by hand. */
private val REPOSITORY_FILE: Path = Path.of("/etc/yum.repos.d/yapyap.repo")

/** What pkexec exits with when the user closes its password dialog. */
private const val DISMISSED = 126

/** How much of a failed run's output its error names: dnf says last what went wrong. */
private const val ERROR_LINES = 5

/**
 * [PackageUpdates] through the package's own helper, which [asRoot] starts as root and which takes only what to do
 * (docs/modules/updates.md §4.2).
 */
internal class LinuxPackageUpdates(
    private val asRoot: List<String>,
    private val repositoryFile: Path,
) : PackageUpdates {
    override suspend fun isSetUp(): Boolean = withContext(Dispatchers.IO) { repositoryFile.exists() }

    override suspend fun setUp(beta: Boolean): Boolean = run("repository", beta)

    override suspend fun update(beta: Boolean): Boolean = run("update", beta)

    private suspend fun run(action: String, beta: Boolean): Boolean = runInterruptible(Dispatchers.IO) {
        // Into a file: a pipe would break under the package manager, in the middle of its work, if the app ends first.
        val output = Files.createTempFile("yapyap-updates", ".log")
        try {
            val exit = ProcessBuilder(asRoot + listOf(action, if (beta) "beta" else "stable"))
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start()
                .waitFor()
            if (exit != 0 && exit != DISMISSED) {
                throw IOException("yapyap-updates $action: exit $exit, ${output.readLines().takeLast(ERROR_LINES).joinToString(" / ")}")
            }
            exit == 0
        } finally {
            Files.deleteIfExists(output)
        }
    }

    companion object {
        /** Null where the helper cannot work: without polkit or dnf, or on an image-based Fedora, which dnf cannot change. */
        fun ofThisSystem(): LinuxPackageUpdates? {
            val usable = listOf(HELPER, PKEXEC, Path.of("/usr/bin/dnf")).all { it.exists() } &&
                    !Path.of("/run/ostree-booted").exists()
            return if (usable) LinuxPackageUpdates(listOf("$PKEXEC", "$HELPER"), REPOSITORY_FILE) else null
        }
    }
}
