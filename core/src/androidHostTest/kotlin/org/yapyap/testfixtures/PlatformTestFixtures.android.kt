package org.yapyap.testfixtures

import io.ktor.client.webrtc.*
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.persistence.DatabaseConnection

internal actual fun testWebRtcEngine(): WebRtcEngine =
    TODO("[Multiplatform] Android live-test WebRTC engine: supplied with the mobile WebRTC engine work")

internal actual fun openTestMemoryDatabase(): DatabaseConnection =
    TODO("[Multiplatform] Android in-memory database fixture (SQLDelight android driver)")

internal actual fun testFileAccess(): FileAccess =
    TODO("[Multiplatform] Android FileAccess for tests: supplied with the mobile file work")
