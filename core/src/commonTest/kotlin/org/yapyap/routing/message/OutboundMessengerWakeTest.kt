package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.yapyap.protection.sampleTextPayload
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.store.PushWakeMark
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores

class OutboundMessengerWakeTest {

    private val localDevice = PeerId("wakemessengerlocal")
    private val phone = PeerId("wakemessengerphone")
    private val laptop = PeerId("wakemessengerlaptop")
    private val peerAccount = AccountId("wake-messenger-peer")

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private val identity = FakeIdentities(localDevice, devices = mapOf(peerAccount to listOf(phone, laptop)))
    private val h = KernelHarness(identity, stores)

    @Test
    fun sendMessage_wakePhones_marksTheRowsOfDevicesWithAPushTarget() = runTest {
        identity.pushTargets[phone] = PushTarget.Fcm("project", "token")

        h.messenger.sendMessage(peerAccount, sampleTextPayload(), Audience.USERS, wakePhones = true)

        assertEquals(mapOf(phone to PushWakeMark.WANTED, laptop to PushWakeMark.NONE), marks())
        assertTrue(h.pushWakes.calls.isEmpty())
    }

    @Test
    fun sendMessage_withoutWake_marksNothing() = runTest {
        identity.pushTargets[phone] = PushTarget.Fcm("project", "token")

        h.messenger.sendMessage(peerAccount, sampleTextPayload(), Audience.USERS, wakePhones = false)

        assertEquals(mapOf(phone to PushWakeMark.NONE, laptop to PushWakeMark.NONE), marks())
    }

    private suspend fun marks() = h.outbox.enqueued.associate { it.target to h.outbox.row(it.packetId)?.pushWake }
}
