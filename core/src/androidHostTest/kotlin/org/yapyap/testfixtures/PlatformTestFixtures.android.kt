package org.yapyap.testfixtures

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.webrtc.WebRtcEngine
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.DatabaseFactory
import org.yapyap.persistence.DriverFactory

// Host tests run on the local JVM: no Android natives, so plain SQLite through JDBC and the java.nio file access.

internal actual fun testWebRtcEngine(): WebRtcEngine =
    error("The Android host tests run on the local JVM, which has no org.webrtc natives")

internal actual fun openTestMemoryDatabase(): DatabaseConnection =
    DatabaseFactory(object : DriverFactory {
        override fun createDriver(): SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    }).createConnection()

internal actual fun testFileAccess(): FileAccess = NioFileAccess()
