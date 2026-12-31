@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.wiring

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.crypto.IosKeychainKeyringSessionFactory
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.logging.AppLogger
import org.yapyap.logging.FileAppLogger
import org.yapyap.logging.systemLog
import org.yapyap.media.IosMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.media.MediaNative
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.boot.BootConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.IosFileAccess
import org.yapyap.persistence.DriverFactory
import org.yapyap.persistence.IosEncryptedDriverFactory
import org.yapyap.protocol.DeviceType
import org.yapyap.transport.network.IosNetworkMonitor
import org.yapyap.transport.network.NetworkMonitor
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey

/** iOS's factory for [dataDirectory]: a full client. */
public actual class OrchestratorFactory(private val dataDirectory: Path) {
    public actual fun create(): Orchestrator {
        keepOutOfBackups()
        return createOrchestrator(
            dataDirectory = dataDirectory,
            bootConfig = BootConfig(mode = NodeMode.FULL_CLIENT, localDeviceType = DeviceType.APPLE),
            platform = IosPlatform(),
            loopback = LoopbackTransport.NONE,
        )
    }

    /** The keys never leave the phone, so a restored database could not be opened. */
    private fun keepOutOfBackups() {
        SystemFileSystem.createDirectories(dataDirectory)
        val excluded = NSURL.fileURLWithPath(dataDirectory.toString(), isDirectory = true)
            .setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
        check(excluded) { "The data directory cannot be kept out of backups" }
    }
}

internal class IosPlatform : Platform {
    override val keyringSessionFactory: KeyringSessionFactory = IosKeychainKeyringSessionFactory()

    override val networkMonitor: NetworkMonitor = IosNetworkMonitor

    override fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory =
        IosEncryptedDriverFactory(databaseFile, masterKey)

    override fun mediaNative(config: MediaConfig): MediaNative = IosMediaNative(config)

    override fun logger(logDirectory: Path): AppLogger = FileAppLogger(logDirectory) { _, line -> systemLog(line) }

    override fun processEnds(logDirectory: Path): List<ProcessEnd> = emptyList()

    // Nobody edits the settings file by hand on a phone; the GUI's changes apply without a watcher.
    override fun configFileWatcher(file: Path): ConfigFileWatcher = ConfigFileWatcher.NoOp

    override fun fileAccess(): FileAccess = IosFileAccess()

    // No iOS build is released.
    override val releasePlatform: String? = null
}
