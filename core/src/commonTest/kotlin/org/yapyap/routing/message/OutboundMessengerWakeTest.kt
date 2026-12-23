package org.yapyap.routing.message

import kotlinx.coroutines.test.runTest
import org.yapyap.protection.sampleTextPayload
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.routing.router.Audience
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
    fun sendMessage_wakeOnOffline_asksToWakeEveryDeviceOfTheAccount() = runTest {
        stack.outboundMessenger.sendMessage(peerAccount, sampleTextPayload(), Audience.USERS, wakeOnOffline = true)

        assertEquals(
            listOf(phone to PushWakeUrgency.MESSAGE, laptop to PushWakeUrgency.MESSAGE),
            stack.pushWakes.wakes,
        )
    }

    @Test
    fun sendMessage_withoutWake_wakesNobody() = runTest {
        stack.outboundMessenger.sendMessage(peerAccount, sampleTextPayload(), Audience.USERS, wakeOnOffline = false)

        assertTrue(stack.pushWakes.wakes.isEmpty())
        assertEquals(2, stack.outbox.enqueued.size)
    }
}
