package org.yapyap.testfixtures

import io.ktor.client.webrtc.*
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.persistence.DatabaseConnection

/** The target's real WebRTC engine, for the live integration tests. */
internal expect fun testWebRtcEngine(): WebRtcEngine

/** A fresh in-memory database (migrated schema), for the SQL-backed live tests. */
internal expect fun openTestMemoryDatabase(): DatabaseConnection

/** The target's real [FileAccess]. */
internal expect fun testFileAccess(): FileAccess
