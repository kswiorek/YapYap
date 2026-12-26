package org.yapyap.transport.tor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.transport.tor.backend.ReachabilityProof
import org.yapyap.transport.tor.backend.awaitReachabilityProof
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReachabilityProofTest {

    @Test
    fun peerStream_whileTheSelfDialHangs_provesItAndEndsTheDial() = runTest {
        val streams = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val dialEnded = CompletableDeferred<Unit>()
        val proof = async {
            awaitReachabilityProof(streams) {
                try {
                    awaitCancellation()
                } finally {
                    dialEnded.complete(Unit)
                }
            }
        }
        runCurrent()
        assertFalse(proof.isCompleted)

        streams.emit(Unit)

        assertEquals(ReachabilityProof.PEER_STREAM, proof.await())
        assertTrue(dialEnded.isCompleted)
    }

    @Test
    fun peerStream_beforeTheVerification_provesNothing() = runTest {
        val streams = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        streams.emit(Unit)

        val proof = async { awaitReachabilityProof(streams) { awaitCancellation() } }
        runCurrent()

        assertFalse(proof.isCompleted)
        proof.cancel()
    }

    @Test
    fun selfDial_withoutPeers_provesItOrGivesUp() = runTest {
        assertEquals(ReachabilityProof.SELF_DIAL, awaitReachabilityProof(emptyFlow()) { true })
        assertNull(awaitReachabilityProof(emptyFlow()) { false })
    }
}
