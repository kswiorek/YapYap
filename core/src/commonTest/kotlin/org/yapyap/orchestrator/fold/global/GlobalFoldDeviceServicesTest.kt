package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** The fold's trust rules for `SetDeviceServices` (docs/headless/plan.md §9.1): those of `SetSignedPreKey`. */
class GlobalFoldDeviceServicesTest {

    private val account = AccountId("acct")
    private val genesisDevice = PeerId("dev-genesis")
    private val member = PeerId("dev-member")

    private val validSignature = byteArrayOf(1)
    private val invalidSignature = byteArrayOf(0)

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
            val id = MessageId(Uuid.random())
            val anc = order.toSet()
            order.add(id)
            nodes[id] = FoldNode(
                id = id,
                authorDeviceId = author,
                senderAccountId = accountId,
                prevIds = order.dropLast(1).takeLast(1),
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

    private fun addDevice(device: PeerId, spk: ByteArray?, spkSignature: ByteArray?) =
        GlobalEventPayload.AddDevice(
            accountId = account,
            deviceId = device,
            signingPublicKey = key(device.id.length),
            encryptionPublicKey = key(50),
            torEndpoint = TorEndpoint("d.onion"),
            deviceType = DeviceType.DESKTOP,
            keySignature = validSignature,
            signedPreKeyId = spk?.let { "spk" },
            signedPreKeyPublicKey = spk,
            signedPreKeySignature = spkSignature,
        )

    private class World(val chain: Chain, val genesisId: MessageId, val addMemberId: MessageId)

    private fun world(): World {
        val chain = Chain()
        val genesisId = chain.append(genesisDevice, account, GlobalEventPayload.AddAccount(account, key(1), "owner"))
        chain.append(genesisDevice, account, addDevice(genesisDevice, null, null))
        val addMemberId = chain.append(genesisDevice, account, addDevice(member, key(60), validSignature))
        return World(chain, genesisId, addMemberId)
    }

    private suspend fun replay(world: World): ReplayResult = foldToFixpoint(
        order = world.chain.order,
        nodes = world.chain.nodes,
        ancestors = world.chain.ancestors,
        reachable = world.chain.order.toSet(),
        genesis = GenesisInfo(world.genesisId, account),
        genesisKey = GenesisKey(genesisDevice, key(genesisDevice.id.length)),
        crypto = SignatureFirstByteCrypto,
    )

    private fun services(host: String) = GlobalEventPayload.SetDeviceServices(
        listOf(DeviceService.IceServer(listOf("turn:$host:3478"), "user", "secret")),
    )

    @Test
    fun replay_noSetDeviceServices_servicesNodeIsNull() = runTest {
        val result = replay(world())
        assertEquals(null, result.output.devices.getValue(member).servicesNodeId)
    }

    @Test
    fun setDeviceServices_byTheDeviceItself_becomesItsServicesNode() = runTest {
        val world = world()
        val set = world.chain.append(member, account, services("a"))
        val result = replay(world)
        assertEquals(set, result.output.devices.getValue(member).servicesNodeId)
        assertEquals(null, result.output.devices.getValue(genesisDevice).servicesNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(set))
    }

    @Test
    fun setDeviceServices_twoLists_laterInCanonicalOrderWins() = runTest {
        val world = world()
        world.chain.append(member, account, services("a"))
        val second = world.chain.append(member, account, GlobalEventPayload.SetDeviceServices(emptyList()))
        val result = replay(world)
        assertEquals(second, result.output.devices.getValue(member).servicesNodeId)
    }

    @Test
    fun setDeviceServices_authorUnknownToTheFold_staysPendingWithoutEffect() = runTest {
        val world = world()
        val stranger = PeerId("dev-stranger")
        val set = world.chain.append(stranger, account, services("a"))
        val result = replay(world)
        assertEquals(null, result.output.devices[stranger])
        assertEquals(VerificationState.PENDING, result.verdicts[set])
    }

    @Test
    fun setDeviceServices_byBannedDeviceAfterItsRemoval_isIgnored() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val set = world.chain.append(member, account, services("a"))
        val result = replay(world)
        assertEquals(null, result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(set))
    }

    @Test
    fun setDeviceServices_beforeTheDevicesRemoval_leavesNoDeviceToCarryThem() = runTest {
        val world = world()
        world.chain.append(member, account, services("a"))
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertEquals(null, result.output.devices[member])
    }
}
