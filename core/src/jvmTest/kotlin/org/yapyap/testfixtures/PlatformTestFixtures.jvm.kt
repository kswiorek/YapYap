package org.yapyap.testfixtures

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.webrtc.WebRtcEngine
import org.yapyap.media.JvmMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess

/** The desktop engine; closing it closes the whole media stack under it (the test owns it, not the backend). */
internal actual fun testWebRtcEngine(): WebRtcEngine {
    val native = JvmMediaNative(JvmMediaNative.audioModule(withSound = false), MediaConfig())
    return object : WebRtcEngine by native.engine {
        override fun close() = native.close()
    }
}

/** Plain JDBC SQLite, without SQLCipher. */
internal actual fun openTestMemoryDriver(): SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

internal actual fun testFileAccess(): FileAccess = NioFileAccess()
