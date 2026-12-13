package org.yapyap.wiring

import kotlinx.io.files.Path
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.config.JvmConfigFileWatcher
import org.yapyap.crypto.JavaKeyringSessionFactory
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.logging.AppLogger
import org.yapyap.logging.FileAppLogger
import org.yapyap.media.JvmMediaNative
import org.yapyap.media.MediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.boot.BootConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.persistence.DriverFactory
import org.yapyap.persistence.JvmEncryptedDriverFactory
import org.yapyap.protocol.DeviceType
import org.yapyap.transport.network.JvmNetworkMonitor
import org.yapyap.transport.network.NetworkMonitor

/**
 * The desktop's factory for [dataDirectory]: [mode] makes a full client or a headless relay; [loopback] and
 * [keyringNamespace] are the local dev profile (docs/gui-api.md).
 */
public actual class OrchestratorFactory(
    private val dataDirectory: Path,
    private val mode: NodeMode,
    private val loopback: LoopbackTransport = LoopbackTransport.NONE,
    private val keyringNamespace: String? = null,
) {

    public actual fun create(): Orchestrator =
        createOrchestrator(
            dataDirectory = dataDirectory,
            bootConfig = BootConfig(
                mode = mode,
                localDeviceType = if (mode == NodeMode.HEADLESS_RELAY) DeviceType.HEADLESS else DeviceType.DESKTOP,
            ),
            platform = JvmPlatform(keyringNamespace),
            loopback = loopback,
        )
}

internal class JvmPlatform(
    keyringNamespace: String?,
) : Platform {
    override val keyringSessionFactory: KeyringSessionFactory = JavaKeyringSessionFactory(keyringNamespace)

    override val networkMonitor: NetworkMonitor = JvmNetworkMonitor

    override fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory =
        JvmEncryptedDriverFactory(databaseFile, masterKey)

    override fun mediaNative(withSound: Boolean, config: MediaConfig): MediaNative =
        JvmMediaNative(JvmMediaNative.audioModule(withSound), config)

    override fun logger(logDirectory: Path): AppLogger = FileAppLogger(logDirectory) { _, line -> println(line) }

    override fun configFileWatcher(userSettingsFile: Path): ConfigFileWatcher = JvmConfigFileWatcher(userSettingsFile)

    override fun fileAccess(): FileAccess = NioFileAccess()
}
