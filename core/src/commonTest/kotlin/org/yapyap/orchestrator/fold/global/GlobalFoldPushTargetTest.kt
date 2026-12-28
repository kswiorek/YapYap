package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.MEMBER_DEVICE
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.PushTarget
import kotlin.test.Test
import kotlin.test.assertEquals

/** What is specific to `SetPushTarget`; the replace rules are in [GlobalFoldReplacingEventTest]. */
class GlobalFoldPushTargetTest {

    private fun fcmTarget() = GlobalEventPayload.SetPushTarget(PushTarget.Fcm("project", "token"))

    private fun unknownTarget() = GlobalEventPayload.SetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2)))

    @Test
    fun setPushTarget_unknownKind_isVerifiedAndDoesNotHoldBackLaterEvents() = runTest {
        val world = FoldWorld.standard()
        val unknown = world.append(MEMBER_DEVICE, unknownTarget())
        val later = world.append(MEMBER_DEVICE, fcmTarget())
        val result = world.fold()
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(unknown))
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(later))
        assertEquals(later, result.output.devices.getValue(MEMBER_DEVICE).pushTargetNodeId)
    }

    @Test
    fun setPushTarget_unknownKindAfterATarget_isThePushTargetNode() = runTest {
        val world = FoldWorld.standard()
        world.append(MEMBER_DEVICE, fcmTarget())
        val unknown = world.append(MEMBER_DEVICE, unknownTarget())
        assertEquals(unknown, world.fold().output.devices.getValue(MEMBER_DEVICE).pushTargetNodeId)
    }
}
