package org.yapyap.wiring

import kotlinx.io.files.Path
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.logging.AppLogger
import org.yapyap.media.MediaConfig
import org.yapyap.media.MediaNative
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.persistence.DriverFactory
import org.yapyap.transport.network.NetworkMonitor

/**
 * The platform's primitives: what really differs per platform, as inputs to the common wiring. A platform
 * supplies primitives, never components: the wiring builds every backend and chooses loopback stand-ins
 * (a run mode, not a platform difference).
 *
 * A choice that needs no runtime input and is never swapped is an `expect fun` inside its own package
 * (the Tor resource loader); a member here is one that needs an input from the app (an Android `Context`,
 * the keyring namespace) or that tests must replace.
 */
internal interface Platform {
    val keyringSessionFactory: KeyringSessionFactory

    /** Device network observation for the transports; null when the platform has none yet. */
    val networkMonitor: NetworkMonitor?

    fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory

    /**
     * The platform's media stack (its WebRTC engine and the system's devices) for one node; the node closes it on
     * stop. A relay asks for none.
     */
    fun mediaNative(config: MediaConfig): MediaNative

    fun logger(logDirectory: Path): AppLogger

    /**
     * How the app's earlier runs ended, oldest first, as far as the log in [logDirectory] cannot say yet: ends after its
     * last line. Asked before this run logs one. Empty where the system keeps no such record: only Android does.
     */
    fun processEnds(logDirectory: Path): List<ProcessEnd>

    /** Watches [file], one of the data directory's text files that the user may edit. */
    fun configFileWatcher(file: Path): ConfigFileWatcher

    fun fileAccess(): FileAccess

    /** The name this install's file has in the release feed; null when releases have none for it. */
    val releasePlatform: String?
}
