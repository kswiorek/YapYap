package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** `SetDeviceServices` in the fold core: the author device is the subject, the latest valid event wins. */
class GlobalFoldDeviceServicesTest {

    private val account = AccountId("acct")
    private val otherAccount = AccountId("acct-other")
    private val genesisDevice = PeerId("dev-genesis")
    private val member = PeerId("dev-member")
    private val otherDevice = PeerId("dev-other")

    private val validSignature = byteArrayOf(1)

    private object SignatureFirstByteCrypto : FoldCrypto {
        override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = true
        override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean =
            sig.firstOrNull() == 1.toByte()
    }

    private class Chain {
        val order = ArrayList<MessageId>()
        val nodes = HashMap<MessageId, FoldNode>()
        val ancestors = HashMap<MessageId, Set<MessageId>>()

        fun append(author: PeerId, accountId: AccountId, event: GlobalEventPayload): MessageId {
            val id = detached(author, accountId, event, order.toSet())
            order.add(id)
            return id
        }

        /** A node that is not in [order]: the caller places it, so siblings can share one ancestry. */
        fun detached(
            author: PeerId,
            accountId: AccountId,
            event: GlobalEventPayload,
            anc: Set<MessageId>,
        ): MessageId {
            val id = MessageId(Uuid.random())
            nodes[id] = FoldNode(
                id = id,
                authorDeviceId = author,
                senderAccountId = accountId,
                prevIds = anc.toList(),
                authorSignature = byteArrayOf(1),
                signingBytes = byteArrayOf(2),
                event = event,
                unsupported = false,
                derivationOk = true,
            )
            ancestors[id] = anc
            return id
        }
    }

    private fun key(tag: Int) = ByteArray(32) { (tag + it).toByte() }

    private fun addDevice(device: PeerId, accountId: AccountId) = GlobalEventPayload.AddDevice(
        accountId = accountId,
        deviceId = device,
        signingPublicKey = key(device.id.length),
        encryptionPublicKey = key(50),
        torEndpoint = TorEndpoint("d.onion"),
        deviceType = DeviceType.DESKTOP,
        keySignature = validSignature,
    )

    private fun gateway(projectId: String = "yapyap-push") = GlobalEventPayload.SetDeviceServices(
        listOf(DeviceService.PushGateway(FcmClientConfig(projectId, "1:2:android:3", "api-key", "2"), null)),
    )

    private class World(val chain: Chain, val genesisId: MessageId)

    private fun world(): World {
        val chain = Chain()
        val genesisId = chain.append(genesisDevice, account, GlobalEventPayload.AddAccount(account, key(1), "owner"))
        chain.append(genesisDevice, account, addDevice(genesisDevice, account))
        chain.append(genesisDevice, account, addDevice(member, account))
        return World(chain, genesisId)
    }

    private suspend fun replay(
        world: World,
        order: List<MessageId> = world.chain.order,
    ): ReplayResult = foldToFixpoint(
        order = order,
        nodes = world.chain.nodes,
        ancestors = world.chain.ancestors,
        reachable = order.toSet(),
        genesis = GenesisInfo(world.genesisId, account),
        genesisKey = GenesisKey(genesisDevice, key(genesisDevice.id.length)),
        crypto = SignatureFirstByteCrypto,
    )

    @Test
    fun setDeviceServices_byActiveDevice_becomesItsServicesNode() = runTest {
        val world = world()
        val services = world.chain.append(member, account, gateway())
        val result = replay(world)
        assertEquals(services, result.output.devices.getValue(member).servicesNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(services))
    }

    @Test
    fun setDeviceServices_noEvent_servicesNodeIsNull() = runTest {
        val result = replay(world())
        assertNull(result.output.devices.getValue(member).servicesNodeId)
    }

    @Test
    fun setDeviceServices_twoSequential_laterIsTheServicesNode() = runTest {
        val world = world()
        world.chain.append(member, account, gateway("first"))
        val withdrawal = world.chain.append(member, account, GlobalEventPayload.SetDeviceServices(emptyList()))
        val result = replay(world)
        assertEquals(withdrawal, result.output.devices.getValue(member).servicesNodeId)
    }

    @Test
    fun setDeviceServices_concurrentPair_laterInCanonicalOrderWinsAndSwappingTheOrderSwapsTheWinner() = runTest {
        val world = world()
        val frontier = world.chain.order.toSet()
        val a = world.chain.detached(member, account, gateway("a"), frontier)
        val b = world.chain.detached(member, account, gateway("b"), frontier)
        val forward = replay(world, world.chain.order + listOf(a, b))
        val backward = replay(world, world.chain.order + listOf(b, a))
        assertEquals(b, forward.output.devices.getValue(member).servicesNodeId)
        assertEquals(a, backward.output.devices.getValue(member).servicesNodeId)
    }

    @Test
    fun setDeviceServices_byOneDevice_leavesOtherDevicesUntouched() = runTest {
        val world = world()
        world.chain.append(member, account, gateway())
        val result = replay(world)
        assertNull(result.output.devices.getValue(genesisDevice).servicesNodeId)
    }

    @Test
    fun setDeviceServices_laterSignedPreKeyRotation_keepsTheServicesNode() = runTest {
        val world = world()
        val services = world.chain.append(member, account, gateway())
        val rotation = world.chain.append(member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature))
        val result = replay(world)
        val device = result.output.devices.getValue(member)
        assertEquals(rotation, device.signedPreKeyNodeId)
        assertEquals(services, device.servicesNodeId)
    }

    @Test
    fun setDeviceServices_authorUnknownToTheFold_staysPendingWithoutEffect() = runTest {
        val world = world()
        val stranger = PeerId("dev-stranger")
        val services = world.chain.append(stranger, account, gateway())
        val result = replay(world)
        assertNull(result.output.devices[stranger])
        assertEquals(VerificationState.PENDING, result.verdicts[services])
    }

    @Test
    fun setDeviceServices_byBannedDeviceAfterItsRemoval_isIgnored() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val services = world.chain.append(member, account, gateway())
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertNull(result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(services))
    }

    @Test
    fun setDeviceServices_backdatedByBannedDevice_leavesTheDeviceBannedWithoutServices() = runTest {
        val world = world()
        val frontier = world.chain.order.toSet()
        val ban = world.chain.detached(genesisDevice, account, GlobalEventPayload.RemoveDevice(member), frontier)
        val backdated = world.chain.detached(member, account, gateway(), frontier)
        val result = replay(world, world.chain.order + listOf(backdated, ban))
        assertEquals(setOf(member), result.tombstonedDevices)
        assertNull(result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(backdated))
    }

    @Test
    fun setDeviceServices_deviceBannedAfterwards_dropsTheDeviceFromTheOutput() = runTest {
        val world = world()
        val services = world.chain.append(member, account, gateway())
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertNull(result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(services))
    }

    @Test
    fun setDeviceServices_accountRemovedAfterwards_dropsItsDeviceFromTheOutput() = runTest {
        val world = world()
        world.chain.append(genesisDevice, otherAccount, GlobalEventPayload.AddAccount(otherAccount, key(2), "other"))
        world.chain.append(genesisDevice, otherAccount, addDevice(otherDevice, otherAccount))
        world.chain.append(otherDevice, otherAccount, gateway())
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveAccount(otherAccount))
        val result = replay(world)
        assertEquals(setOf(otherDevice), result.tombstonedDevices)
        assertNull(result.output.devices[otherDevice])
    }
}
