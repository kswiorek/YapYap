package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.GENESIS_DEVICE
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GlobalFoldUnsupportedTest {

    private val world = FoldWorld.standard()
    private val newDevice = PeerId("dev-new")

    /** Rejects every signature over [forged]'s bytes, accepts the rest. */
    private class RejectingCrypto(private val forged: ByteArray) : FoldCrypto {
        override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean =
            !msg.contentEquals(forged)

        override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean = true
    }

    @Test
    fun replay_unsupportedNode_getsUnsupportedVerdictAndIsNotFolded() = runTest {
        val unsupported = world.append(GENESIS_DEVICE, event = null, unsupported = true)

        val result = world.fold()

        assertEquals(VerificationState.UNSUPPORTED, result.verdicts.getValue(unsupported))
    }

    @Test
    fun replay_childOfUnsupportedNode_staysPendingNotRejected() = runTest {
        world.append(GENESIS_DEVICE, event = null, unsupported = true)
        val child = world.append(GENESIS_DEVICE, world.addDevice(newDevice))

        val result = world.fold()

        assertEquals(VerificationState.PENDING, result.verdicts[child])
        assertNull(result.output.devices[newDevice])
    }

    @Test
    fun replay_nodeBecomesReadable_isFoldedAndReleasesDescendants() = runTest {
        val node = world.append(GENESIS_DEVICE, event = null, unsupported = true)
        val child = world.append(GENESIS_DEVICE, world.addDevice(PeerId("dev-child")))
        world.nodes[node] = world.nodes.getValue(node).copy(event = world.addDevice(newDevice), unsupported = false)

        val result = world.fold()

        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(node))
        assertNotNull(result.output.devices[newDevice])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(child))
    }

    @Test
    fun replay_unsupportedNodeWithBadSignature_isRejectedAndHoldsDescendantsBack() = runTest {
        val forged = byteArrayOf(9)
        val node = world.append(GENESIS_DEVICE, event = null, unsupported = true, signingBytes = forged)
        val child = world.append(GENESIS_DEVICE, world.addDevice(newDevice))

        val result = world.fold(crypto = RejectingCrypto(forged))

        assertEquals(VerificationState.REJECTED, result.verdicts.getValue(node))
        assertEquals(VerificationState.PENDING, result.verdicts[child])
        assertNull(result.output.devices[newDevice])
    }

    @Test
    fun replay_unsupportedNodeWithUnresolvableAuthor_isPending() = runTest {
        val node = world.append(PeerId("dev-stranger"), event = null, unsupported = true)

        val result = world.fold()

        assertEquals(VerificationState.PENDING, result.verdicts.getValue(node))
    }

    @Test
    fun replay_nullEventWithoutUnsupportedFlag_isRejected() = runTest {
        val node = world.append(GENESIS_DEVICE, event = null)

        val result = world.fold()

        assertEquals(VerificationState.REJECTED, result.verdicts.getValue(node))
    }
}
