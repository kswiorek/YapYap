package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** The fold's rules for `SetNetworkPolicySource` (docs/modules/updates.md §2.2): admins only, the last valid one wins. */
class GlobalFoldNetworkPolicySourceTest {

    private val owner = AccountId("owner")
    private val ownerDevice = PeerId("dev-owner")
    private val other = AccountId("other")
    private val otherDevice = PeerId("dev-other")

    private val validSignature = byteArrayOf(1)

    private object SignatureFirstByteCrypto : FoldCrypto {
        override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = true
        override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean =
            sig.firstOrNull() == 1.toByte()
    }

    /** A linear chain: every node has the previous one as parent and all earlier ones as ancestors. */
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

    private fun addDevice(accountId: AccountId, device: PeerId, keySignature: ByteArray) =
        GlobalEventPayload.AddDevice(
            accountId = accountId,
            deviceId = device,
            signingPublicKey = key(device.id.length),
            encryptionPublicKey = key(50),
            torEndpoint = TorEndpoint("d.onion"),
            deviceType = DeviceType.DESKTOP,
            keySignature = keySignature,
            signedPreKeyId = null,
            signedPreKeyPublicKey = null,
            signedPreKeySignature = null,
        )

    private class World(val chain: Chain, val genesisId: MessageId)

    /** The owner with one device, and a sponsored member account with one device. */
    private fun world(): World {
        val chain = Chain()
        val genesisId = chain.append(ownerDevice, owner, GlobalEventPayload.AddAccount(owner, key(1), "owner"))
        chain.append(ownerDevice, owner, addDevice(owner, ownerDevice, validSignature))
        chain.append(ownerDevice, owner, GlobalEventPayload.AddAccount(other, key(2), "other"))
        chain.append(ownerDevice, owner, addDevice(other, otherDevice, validSignature))
        return World(chain, genesisId)
    }

    private suspend fun replay(world: World): ReplayResult = foldToFixpoint(
        order = world.chain.order,
        nodes = world.chain.nodes,
        ancestors = world.chain.ancestors,
        reachable = world.chain.order.toSet(),
        genesis = GenesisInfo(world.genesisId, owner),
        genesisKey = GenesisKey(ownerDevice, key(ownerDevice.id.length)),
        crypto = SignatureFirstByteCrypto,
    )

    private fun source(url: String) = GlobalEventPayload.SetNetworkPolicySource(url)

    @Test
    fun replay_noSource_isNull() = runTest {
        val result = replay(world())
        assertEquals(null, result.output.networkPolicySourceNodeId)
        assertEquals(setOf(otherDevice, ownerDevice), result.output.devices.keys)
    }

    @Test
    fun source_byTheOwner_isTheNetworks() = runTest {
        val world = world()
        val set = world.chain.append(ownerDevice, owner, source("https://a.example/network.toml"))
        assertEquals(set, replay(world).output.networkPolicySourceNodeId)
    }

    @Test
    fun source_twoValid_laterInCanonicalOrderWins_evenWhenEmpty() = runTest {
        val world = world()
        world.chain.append(ownerDevice, owner, source("https://a.example/network.toml"))
        val reset = world.chain.append(ownerDevice, owner, source(""))
        assertEquals(reset, replay(world).output.networkPolicySourceNodeId)
    }

    @Test
    fun source_byAMember_isIgnored() = runTest {
        val world = world()
        val set = world.chain.append(ownerDevice, owner, source("https://a.example/network.toml"))
        val byMember = world.chain.append(otherDevice, other, source("https://evil.example/network.toml"))
        val result = replay(world)
        assertEquals(set, result.output.networkPolicySourceNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(byMember))
    }

    @Test
    fun source_byAGrantedAdmin_counts() = runTest {
        val world = world()
        world.chain.append(ownerDevice, owner, GlobalEventPayload.GrantAdmin(other))
        val set = world.chain.append(otherDevice, other, source("https://b.example/network.toml"))
        assertEquals(set, replay(world).output.networkPolicySourceNodeId)
    }

    @Test
    fun source_byAnAdminAfterTheirDemotion_isIgnored() = runTest {
        val world = world()
        world.chain.append(ownerDevice, owner, GlobalEventPayload.GrantAdmin(other))
        world.chain.append(ownerDevice, owner, GlobalEventPayload.RemoveAdmin(other))
        world.chain.append(otherDevice, other, source("https://b.example/network.toml"))
        assertEquals(null, replay(world).output.networkPolicySourceNodeId)
    }

    @Test
    fun source_notHttps_isIgnored() = runTest {
        val world = world()
        val set = world.chain.append(ownerDevice, owner, source("https://a.example/network.toml"))
        val plain = world.chain.append(ownerDevice, owner, source("http://a.example/network.toml"))
        val result = replay(world)
        assertEquals(set, result.output.networkPolicySourceNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(plain))
    }

    @Test
    fun source_byABannedDevice_isIgnored() = runTest {
        val world = world()
        world.chain.append(ownerDevice, owner, GlobalEventPayload.GrantAdmin(other))
        world.chain.append(ownerDevice, owner, GlobalEventPayload.RemoveDevice(otherDevice))
        world.chain.append(otherDevice, other, source("https://b.example/network.toml"))
        assertEquals(null, replay(world).output.networkPolicySourceNodeId)
    }
}
