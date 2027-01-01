package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the owner's relay may sign: a stolen one must not act as its owner. */
class RelayAuthorityTest {
    private lateinit var h: ProjectorHarness
    private lateinit var relay: TestDevice

    private fun networkWithRelay(body: suspend TestScope.() -> Unit) = runTest {
        h = ProjectorHarness.create(this)
        h.start()
        runCurrent()
        h.genesis()
        relay = h.newDevice(h.account, "relay", DeviceType.HEADLESS)
        h.tickTo(11_000)
        h.projector.publishOwnAccountDevice(h.invite(relay))
        runCurrent()
        body()
    }

    @AfterTest
    fun close() = h.close()

    /** Delivers the relay's [event]: it is authentic, so stored VERIFIED whether or not it has an effect. */
    private suspend fun TestScope.relaySigns(event: GlobalEventPayload) {
        val id = h.deliver(relay, 12_000, event)
        runCurrent()
        assertEquals(VerificationState.VERIFIED, h.verdictOf(id))
    }

    @Test
    fun relay_cannotUseItsOwnersAdminRights() = networkWithRelay {
        val (member, device) = h.sponsor("member", at = 11_500)
        val (admin, _) = h.sponsor("admin", grantAdmin = true, at = 11_501)
        runCurrent()

        relaySigns(GlobalEventPayload.GrantAdmin(member.accountId))
        relaySigns(GlobalEventPayload.RemoveAdmin(admin.accountId))
        relaySigns(GlobalEventPayload.RemoveDevice(device.deviceId))
        relaySigns(GlobalEventPayload.RemoveAccount(admin.accountId, null))
        relaySigns(GlobalEventPayload.SetNetworkPolicySource("https://evil.example/network.toml"))

        assertFalse(h.identity.isAccountAdmin(member.accountId))
        assertTrue(h.identity.isAccountAdmin(admin.accountId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(device.deviceId))
        assertEquals(NetworkPolicySource.Default, h.projector.networkPolicySource.value)
    }

    @Test
    fun relay_cannotHandTheNetworkOver() = networkWithRelay {
        val (member, _) = h.sponsor("member", at = 11_500)
        runCurrent()

        relaySigns(GlobalEventPayload.RemoveAccount(h.account.accountId, member.accountId))

        assertTrue(h.identity.isAccountOwner(h.account.accountId))
    }

    @Test
    fun relay_cannotAddDevicesOrAccountsOfItsOwnAccord() = networkWithRelay {
        val extra = h.newDevice(h.account, "extra")
        val stranger = h.newAccount("stranger")
        val strangersDevice = h.newDevice(stranger, "strangers-device")

        relaySigns(addDeviceEvent(h.account, extra))
        relaySigns(addAccountEvent(stranger))
        relaySigns(h.keyedAddEvent(stranger, strangersDevice))

        assertNotEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(extra.deviceId))
        assertNull(h.identity.getAccountStatus(stranger.accountId))
        assertNotEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(strangersDevice.deviceId))
    }

    @Test
    fun relay_cannotChangeItsOwnersProfileOrDevices() = networkWithRelay {
        val writes = h.metadata.replaceCount

        relaySigns(GlobalEventPayload.UpdateAccountMetadata(listOf(MetadataEntry("name", "evil")), emptyList()))
        relaySigns(GlobalEventPayload.RemoveDevice(h.oldPhone.deviceId))

        assertEquals(writes, h.metadata.replaceCount)
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))
    }

    @Test
    fun relay_rotatesItsPreKeyAndPublishesItsServices() = networkWithRelay {
        val spk = h.rotatedSpk(relay)
        val services = listOf(DeviceService.IceServer(listOf("turn:relay.example"), null, null))

        relaySigns(GlobalEventPayload.SetSignedPreKey(spk.publicKey.bytes, spk.signature))
        relaySigns(GlobalEventPayload.SetDeviceServices(services))

        assertContentEquals(
            spk.publicKey.bytes,
            h.identity.getDeviceIdentity(relay.deviceId)?.signedPreKey?.publicKey?.bytes,
        )
        assertEquals(1, h.seen.count { it == IdentityStateChange.DeviceServicesChanged(relay.deviceId) })
    }

    @Test
    fun relay_carriesARecoverySignedByTheAccountKey() = networkWithRelay {
        val (member, _) = h.sponsor("member", at = 11_500)
        runCurrent()
        val recovered = h.newDevice(member, "recovered")

        relaySigns(h.keyedAddEvent(member, recovered))

        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(recovered.deviceId))
    }
}
