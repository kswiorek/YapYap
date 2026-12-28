package org.yapyap.testfixtures

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.NO_VERSION_CHECK
import io.ktor.client.webrtc.WebRtcEngine
import org.yapyap.media.IosMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.IosFileAccess

internal actual fun testWebRtcEngine(): WebRtcEngine = IosMediaNative(MediaConfig()).engine

internal actual fun openTestMemoryDriver(): SqlDriver = NativeSqliteDriver(
    DatabaseConfiguration(
        name = null,
        inMemory = true,
        version = NO_VERSION_CHECK,
        create = {},
        extendedConfig = DatabaseConfiguration.Extended(foreignKeyConstraints = true),
    ),
)

internal actual fun testFileAccess(): FileAccess = IosFileAccess()
