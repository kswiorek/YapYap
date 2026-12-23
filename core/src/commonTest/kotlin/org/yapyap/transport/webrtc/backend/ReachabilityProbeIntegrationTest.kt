package org.yapyap.transport.webrtc.backend

import kotlinx.coroutines.runBlocking
import org.yapyap.testfixtures.testWebRtcEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A real probe against the platform's WebRTC engine.
 *
 * Enabled only with Gradle `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`).
 */
class ReachabilityProbeIntegrationTest {

    /** A real probe on this machine finds at least its own interfaces (host candidates). */
    @Test
    fun reachabilityProbe_findsHostCandidates() = runBlocking {
        val engine = testWebRtcEngine()
        try {
            val result = probeReachability(engine, iceServers = emptyList(), timeout = 10.seconds, candidateReplay = 256)
            assertTrue(result.host, "expected host candidates, got $result")
            assertEquals(false, result.reflexive, "no STUN server was given")
        } finally {
            engine.close()
        }
    }
}
