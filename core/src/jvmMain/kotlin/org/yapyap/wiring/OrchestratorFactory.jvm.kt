package org.yapyap.wiring

import kotlinx.io.files.Path
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.config.JvmConfigFileWatcher
import org.yapyap.crypto.FileKeyringSessionFactory
import org.yapyap.crypto.JavaKeyringSessionFactory
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.logging.AppLogger
import org.yapyap.logging.FileAppLogger
import org.yapyap.logging.LogConfig
import org.yapyap.logging.LogLevel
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
 * [keyringNamespace] are the local dev profile (docs/gui-api.md). [keyFile] keeps the keys in that file instead of
 * the OS keyring, as a headless relay does (docs/headless/plan.md §6); it must be outside [dataDirectory]. [debugLog]
 * logs at DEBUG instead of INFO (on by default in the dev profile). A relay logs to the console only (journald keeps
 * it); a client to its file and the console.
 */
public actual class OrchestratorFactory(
    private val dataDirectory: Path,
    private val mode: NodeMode,
    private val loopback: LoopbackTransport = LoopbackTransport.NONE,
    private val keyringNamespace: String? = null,
    private val keyFile: Path? = null,
    private val debugLog: Boolean = loopback != LoopbackTransport.NONE || keyringNamespace != null,
) {
    init {
        // A reset wipes the data directory, and boot clears keys orphaned from it (guide §7).
        require(keyFile == null || !java.nio.file.Path.of(keyFile.toString()).toAbsolutePath()
            .startsWith(java.nio.file.Path.of(dataDirectory.toString()).toAbsolutePath())) {
            "The key file must be outside the data directory"
        }
    }

    public actual fun create(): Orchestrator =
        createOrchestrator(
            dataDirectory = dataDirectory,
            bootConfig = BootConfig(
                mode = mode,
                localDeviceType = if (mode == NodeMode.HEADLESS_RELAY) DeviceType.HEADLESS else DeviceType.DESKTOP,
            ),
            platform = JvmPlatform(
                keyringSessionFactory = keyFile?.let { FileKeyringSessionFactory(java.nio.file.Path.of(it.toString())) }
                    ?: JavaKeyringSessionFactory(keyringNamespace),
                logConfig = LogConfig(
                    minLevel = if (debugLog) LogLevel.DEBUG else LogLevel.INFO,
                    toFile = mode != NodeMode.HEADLESS_RELAY,
                ),
            ),
            loopback = loopback,
        )
}

/** The JVM's primitives; the keyring and the log output are inputs, since a headless relay differs in both. */
internal class JvmPlatform(
    override val keyringSessionFactory: KeyringSessionFactory,
    private val logConfig: LogConfig = LogConfig(),
) : Platform {
    override val networkMonitor: NetworkMonitor = JvmNetworkMonitor

    override fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory =
        JvmEncryptedDriverFactory(databaseFile, masterKey)

    override fun mediaNative(withSound: Boolean, config: MediaConfig): MediaNative =
        JvmMediaNative(JvmMediaNative.audioModule(withSound), config)

    override fun logger(logDirectory: Path): AppLogger = FileAppLogger(logDirectory, logConfig) { _, line -> println(line) }

    override fun configFileWatcher(userSettingsFile: Path): ConfigFileWatcher = JvmConfigFileWatcher(userSettingsFile)

    override fun fileAccess(): FileAccess = NioFileAccess()
}
