package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.GENESIS_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.INVALID_SIGNATURE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.MEMBER_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.VALID_SIGNATURE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.key
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals

/** What is specific to `SetSignedPreKey`; the replace rules are in [GlobalFoldReplacingEventTest]. */
class GlobalFoldSetSignedPreKeyTest {

    private val world = FoldWorld.standard(memberSignedPreKey = key(60))
    private val addMemberId = world.order.last()

    private fun rotate(
        publicKey: ByteArray,
        signature: ByteArray = VALID_SIGNATURE,
        by: PeerId = MEMBER_DEVICE,
    ): MessageId = world.append(by, GlobalEventPayload.SetSignedPreKey(publicKey, signature))

    private suspend fun currentNode(device: PeerId = MEMBER_DEVICE): MessageId? =
        world.fold().output.devices.getValue(device).signedPreKeyNodeId

    @Test
    fun deviceAddedWithSpk_signedPreKeyNode_isTheAddDeviceNode() = runTest {
        assertEquals(addMemberId, currentNode())
    }

    @Test
    fun deviceAddedWithoutSpk_signedPreKeyNode_isNull() = runTest {
        assertEquals(null, currentNode(GENESIS_DEVICE))
    }

    @Test
    fun setSignedPreKey_signatureDoesNotVerify_isIgnored() = runTest {
        val rotation = rotate(key(70), INVALID_SIGNATURE)
        assertEquals(addMemberId, currentNode())
        assertEquals(VerificationState.VERIFIED, world.fold().verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_invalidLaterRotation_leavesEarlierValidOneCurrent() = runTest {
        val first = rotate(key(70))
        rotate(key(80), INVALID_SIGNATURE)
        assertEquals(first, currentNode())
    }

    @Test
    fun setSignedPreKey_keyOfAnotherSizeThanTheDevicesEncryptionKey_isIgnored() = runTest {
        for ((case, publicKey) in listOf("shorter" to key(70).copyOf(16), "longer" to key(70) + byteArrayOf(1))) {
            val world = FoldWorld.standard(memberSignedPreKey = key(60))
            val added = world.order.last()
            val rotation = world.append(MEMBER_DEVICE, GlobalEventPayload.SetSignedPreKey(publicKey, VALID_SIGNATURE))
            val result = world.fold()
            assertEquals(added, result.output.devices.getValue(MEMBER_DEVICE).signedPreKeyNodeId, case)
            assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation), case)
        }
    }

    @Test
    fun setSignedPreKey_wrongSizedRotation_doesNotBlockALaterCorrectlySizedOne() = runTest {
        rotate(key(70).copyOf(16))
        val good = rotate(key(80))
        assertEquals(good, currentNode())
    }

    @Test
    fun setSignedPreKey_wrongSizedRotationOfADeviceAddedWithoutSpk_isIgnored() = runTest {
        rotate(key(70).copyOf(16), by = GENESIS_DEVICE)
        assertEquals(null, currentNode(GENESIS_DEVICE))
    }
}
