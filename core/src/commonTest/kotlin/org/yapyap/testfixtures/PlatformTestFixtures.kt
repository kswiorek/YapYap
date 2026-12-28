package org.yapyap.testfixtures

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.webrtc.*
import org.yapyap.orchestrator.file.io.FileAccess

/** The target's real WebRTC engine, for the live integration tests. */
internal expect fun testWebRtcEngine(): WebRtcEngine

/** A new, empty in-memory SQLite store without a schema. For a migrated database see `openMemoryDatabase`. */
internal expect fun openTestMemoryDriver(): SqlDriver

/** The target's real [FileAccess]. */
internal expect fun testFileAccess(): FileAccess
