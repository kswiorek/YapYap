package org.yapyap.gui.session

import org.yapyap.config.ReleaseAsset

/** What a user does to get a new release on this install (docs/modules/updates.md §4). */
enum class UpdateMethod {
    /** Nothing is shown: a development run, or a platform without releases. */
    NONE,

    /** The system's package manager installs it; the app only says it is out. */
    PACKAGE_MANAGER,

    /** The app downloads and runs the installer itself ([AppUpdater.install]). */
    INSTALLER,

    /** The user downloads this platform's file and installs it by hand. */
    DOWNLOAD,

    /** The user picks a file on the release's page. */
    RELEASE_PAGE,
}

/** How this install gets updated; each platform's entry point hands its own to [YapSession]. */
interface AppUpdater {
    val method: UpdateMethod

    /**
     * The version already installed over the running one, which a [restart] starts (a package manager replaced the
     * files under the app); null when the running one is what is installed.
     */
    suspend fun installedOverRunning(): String?

    /** Stops the app and starts what is installed now. */
    fun restart()

    /**
     * [UpdateMethod.INSTALLER]: downloads [asset], checks its digest, then stops the app and runs the installer, which
     * starts the new version. [onProgress] gets whole percents. Throws when the download fails or is not what the
     * release names; the app then goes on running.
     */
    suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit)

    object None : AppUpdater {
        override val method = UpdateMethod.NONE
        override suspend fun installedOverRunning(): String? = null
        override fun restart() = Unit
        override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit) = Unit
    }
}
