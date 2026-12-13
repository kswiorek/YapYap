package org.yapyap.wiring

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.io.files.Path
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.crypto.AndroidKeystoreKeyringSessionFactory
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.logging.AppLogger
import org.yapyap.logging.FileAppLogger
import org.yapyap.logging.logcat
import org.yapyap.media.AndroidMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.media.MediaNative
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.boot.BootConfig
import org.yapyap.orchestrator.file.io.AndroidFileAccess
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.persistence.AndroidEncryptedDriverFactory
import org.yapyap.persistence.DriverFactory
import org.yapyap.protocol.DeviceType
import org.yapyap.transport.network.AndroidNetworkMonitor
import org.yapyap.transport.network.NetworkMonitor
import java.io.File

/**
 * Android's factory for [dataDirectory]: a full client on [context]'s application. [loopback] and [keyringNamespace]
 * are the local dev profile (docs/gui-api.md).
 */
public actual class OrchestratorFactory(
    context: Context,
    private val dataDirectory: Path,
    private val loopback: LoopbackTransport = LoopbackTransport.NONE,
    private val keyringNamespace: String? = null,
) {
    private val context: Context = context.applicationContext

    public actual fun create(): Orchestrator =
        createOrchestrator(
            dataDirectory = dataDirectory,
            bootConfig = BootConfig(mode = NodeMode.FULL_CLIENT, localDeviceType = DeviceType.ANDROID),
            platform = AndroidPlatform(context, keyringNamespace),
            loopback = loopback,
        )
}

internal class AndroidPlatform(
    private val context: Context,
    keyringNamespace: String?,
) : Platform {
    // Outside the data directory, and never backed up: Keystore keys do not restore, so neither should their entries.
    override val keyringSessionFactory: KeyringSessionFactory =
        AndroidKeystoreKeyringSessionFactory(File(context.noBackupFilesDir, "keyring"), keyringNamespace)

    override val networkMonitor: NetworkMonitor = AndroidNetworkMonitor.of(context)

    override fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory =
        AndroidEncryptedDriverFactory(databaseFile, masterKey)

    override fun mediaNative(withSound: Boolean, config: MediaConfig): MediaNative = AndroidMediaNative(context)

    override fun logger(logDirectory: Path): AppLogger = FileAppLogger(logDirectory, console = ::logcat)

    // Nobody edits the settings file by hand on a phone; the GUI's changes apply without a watcher.
    override fun configFileWatcher(userSettingsFile: Path): ConfigFileWatcher = object : ConfigFileWatcher {
        override fun changes(): Flow<Unit> = emptyFlow()
    }

    override fun fileAccess(): FileAccess = AndroidFileAccess(context.contentResolver)
}
