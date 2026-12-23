package org.yapyap.routing.message

import kotlinx.coroutines.test.runTest
import org.yapyap.protection.sampleTextPayload
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.Audience
import org.yapyap.routing.store.PushWakeMark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OutboundMessengerWakeTest {

    private val localDevice = PeerId("wakemessengerlocal")
    private val phone = PeerId("wakemessengerphone")
    private val laptop = PeerId("wakemessengerlaptop")
    private val peerAccount = AccountId("wake-messenger-peer")

    private val stack = buildSyncRoutingStack(
        localDevice = testDeviceIdentity(localDevice),
        peersByAccount = mapOf(peerAccount to listOf(phone, laptop)),
    )

    @Test
    fun sendMessage_wakeOnOffline_marksTheRowsOfDevicesWithAPushTarget() = runTest {
        stack.identity.pushTargets[phone] = PushTarget.Fcm("project", "token")

        stack.outboundMessenger.sendMessage(peerAccount, sampleTextPayload(), Audience.USERS, wakeOnOffline = true)

        assertEquals(mapOf(phone to PushWakeMark.WANTED, laptop to PushWakeMark.NONE), marks())
        assertTrue(stack.pushWakes.calls.isEmpty())
    }

    @Test
    fun sendMessage_withoutWake_marksNothing() = runTest {
        stack.identity.pushTargets[phone] = PushTarget.Fcm("project", "token")

        stack.outboundMessenger.sendMessage(peerAccount, sampleTextPayload(), Audience.USERS, wakeOnOffline = false)

        assertEquals(mapOf(phone to PushWakeMark.NONE, laptop to PushWakeMark.NONE), marks())
    }

    private fun marks() = stack.outbox.enqueued.associate { it.target to stack.outbox.pushWakeOf(it.packetId) }
}
