package org.yapyap.testfixtures

import io.ktor.client.webrtc.WebRtcEngine
import org.yapyap.media.JvmMediaNative
import org.yapyap.media.MediaConfig
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.JvmFileAccess
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.openMemoryDatabase

/** The desktop engine; closing it closes the whole media stack under it (the test owns it, not the backend). */
internal actual fun testWebRtcEngine(): WebRtcEngine {
    val native = JvmMediaNative(JvmMediaNative.audioModule(withSound = false), MediaConfig())
    return object : WebRtcEngine by native.engine {
        override fun close() = native.close()
    }
}

internal actual fun openTestMemoryDatabase(): DatabaseConnection = openMemoryDatabase()

internal actual fun testFileAccess(): FileAccess = JvmFileAccess()
