package org.yapyap.testfixtures

import io.ktor.client.webrtc.*
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.persistence.DatabaseConnection

internal actual fun testWebRtcEngine(): WebRtcEngine =
    TODO("[Multiplatform] iOS live-test WebRTC engine: supplied with the mobile WebRTC engine work")

internal actual fun openTestMemoryDatabase(): DatabaseConnection =
    TODO("[Multiplatform] iOS in-memory database fixture (SQLDelight ios driver)")

internal actual fun testFileAccess(): FileAccess =
    TODO("[Multiplatform] iOS FileAccess for tests: supplied with the mobile file work")
