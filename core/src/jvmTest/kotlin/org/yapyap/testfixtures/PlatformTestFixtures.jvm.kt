package org.yapyap.testfixtures

import io.ktor.client.webrtc.*
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.JvmFileAccess
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.transport.webrtc.engine.jvmDataWebRtcEngine

internal actual fun testWebRtcEngine(): WebRtcEngine = jvmDataWebRtcEngine()

internal actual fun openTestMemoryDatabase(): DatabaseConnection = openMemoryDatabase()

internal actual fun testFileAccess(): FileAccess = JvmFileAccess()
