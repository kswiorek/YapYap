package org.yapyap.routing.presence

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.testfixtures.TestStores
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PresenceServiceTest {
    private val account = AccountId("presence-account")
    private val desktop = PeerId("presence-desktop")
    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private fun TestScope.harness() =
        PeerPacketHarness(this, stores, devices = mapOf(account to listOf(desktop)))

    @Test
    fun transportStatus_beforeTheAddressIsProven_saysWhetherAPeerIsLinked() = runTest {
        val h = harness()
        val service = h.presence()
        service.runIn(backgroundScope)
        runCurrent()
        assertEquals(LocalTransportStatus.WarmingUp(linked = false), service.localTransportStatus.value)

        h.openLink(desktop)
        runCurrent()
        assertEquals(LocalTransportStatus.WarmingUp(linked = true), service.localTransportStatus.value)
    }
}
