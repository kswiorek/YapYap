package org.yapyap.gui.session

import org.yapyap.config.ReleaseAsset

/** What a user does to get a new release on this install (docs/modules/updates.md §4). */
enum class UpdateMethod {
    /** Nothing is shown: a development run, or a platform without releases. */
    NONE,

    /** The system's package manager installs it; the app only says it is out. */
    PACKAGE_MANAGER,

    /** The app has the system's package manager install it ([AppUpdater.packages]), which asks for the password. */
    PACKAGE_MANAGER_PROMPT,

    /** The app downloads and runs the installer itself ([AppUpdater.install]). */
    INSTALLER,

    /** The user downloads this platform's file and installs it by hand. */
    DOWNLOAD,

    /** The user picks a file on the release's page. */
    RELEASE_PAGE,
}

/**
 * YapYap's repository in the system's package manager. Every change asks for the password in the system's own dialog,
 * so it can take as long as the user does; it throws when the system refuses or fails.
 */
interface PackageUpdates {
    /** Whether the system's own updates cover YapYap. */
    suspend fun isSetUp(): Boolean

    /** Adds the repository, or changes whether it offers [beta] versions; false when the user closed the dialog. */
    suspend fun setUp(beta: Boolean): Boolean

    /** [setUp], and installs the newest version under the running app; false when the user closed the dialog. */
    suspend fun update(beta: Boolean): Boolean
}

/** How this install gets updated; each platform's entry point hands its own to [YapSession]. */
interface AppUpdater {
    val method: UpdateMethod

    /** What the app can ask of the system's package manager; set exactly for [UpdateMethod.PACKAGE_MANAGER_PROMPT]. */
    val packages: PackageUpdates? get() = null

    /**
     * The version already installed over the running one, which a [restart] starts (a package manager replaced the
     * files under the app); null when the running one is what is installed.
     */
    suspend fun installedOverRunning(): String?

    /** Stops the app and starts what is installed now. */
    fun restart()

    /**
     * [UpdateMethod.INSTALLER]: downloads [asset], checks its digest, then stops the app and runs the installer, which
     * starts the new version; on Android the system installs it and ends the app. [onProgress] gets whole percents. False
     * when the user refused the system's question. Throws when the download fails or is not what the release names, and
     * when the system refuses it; the app then goes on running.
     */
    suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit): Boolean

    object None : AppUpdater {
        override val method = UpdateMethod.NONE
        override suspend fun installedOverRunning(): String? = null
        override fun restart() = Unit
        override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit) = false
    }
}
