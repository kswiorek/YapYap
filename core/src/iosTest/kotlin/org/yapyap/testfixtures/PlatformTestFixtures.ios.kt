package org.yapyap.testfixtures

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.NO_VERSION_CHECK
import io.ktor.client.webrtc.WebRtcEngine
import org.yapyap.media.IosMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.IosFileAccess
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.DatabaseFactory
import org.yapyap.persistence.DriverFactory

internal actual fun testWebRtcEngine(): WebRtcEngine = IosMediaNative(MediaConfig()).engine

internal actual fun openTestMemoryDatabase(): DatabaseConnection =
    DatabaseFactory(MemoryDriverFactory).createConnection()

internal actual fun testFileAccess(): FileAccess = IosFileAccess()

private object MemoryDriverFactory : DriverFactory {
    override fun createDriver() = NativeSqliteDriver(
        DatabaseConfiguration(
            name = null,
            inMemory = true,
            version = NO_VERSION_CHECK,
            create = {},
            extendedConfig = DatabaseConfiguration.Extended(foreignKeyConstraints = true),
        ),
    )
}
