package org.yapyap.orchestrator

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.io.files.Path
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.crypto.store.MapBackedKeyringSessionFactory
import org.yapyap.logging.AppLogger
import org.yapyap.logging.NoopAppLogger
import org.yapyap.media.JvmMediaNative
import org.yapyap.media.MediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.boot.BootConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.persistence.DriverFactory
import org.yapyap.protocol.DeviceType
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.wiring.Platform
import org.yapyap.wiring.ProcessEnd
import org.yapyap.wiring.createOrchestrator

/** A JVM platform with plain SQLite and an in-memory keyring. */
internal class TestPlatform(
    override val keyringSessionFactory: KeyringSessionFactory = MapBackedKeyringSessionFactory(),
) : Platform {
    override val networkMonitor: NetworkMonitor? = null

    override fun driverFactory(masterKey: ByteArray, databaseFile: Path): DriverFactory =
        object : DriverFactory {
            override fun createDriver(): SqlDriver = JdbcSqliteDriver("jdbc:sqlite:$databaseFile")
        }

    override fun mediaNative(config: MediaConfig): MediaNative =
        JvmMediaNative(JvmMediaNative.audioModule(withSound = false), config)

    override fun logger(logDirectory: Path): AppLogger = NoopAppLogger

    override fun processEnds(logDirectory: Path): List<ProcessEnd> = emptyList()

    override fun configFileWatcher(file: Path): ConfigFileWatcher = ConfigFileWatcher.NoOp

    override fun fileAccess(): FileAccess = NioFileAccess()

    override val releasePlatform: String? = null
}

/** A full-client desktop orchestrator on [dir], wired like production but on [platform]. */
internal fun testOrchestrator(dir: Path, platform: Platform = TestPlatform()): DefaultOrchestrator =
    createOrchestrator(
        dataDirectory = dir,
        bootConfig = BootConfig(mode = NodeMode.FULL_CLIENT, localDeviceType = DeviceType.DESKTOP),
        platform = platform,
    )
