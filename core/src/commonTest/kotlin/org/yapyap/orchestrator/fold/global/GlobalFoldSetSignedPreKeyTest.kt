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

class GlobalFoldSetSignedPreKeyTest {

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

    @Test
    fun deviceAddedWithSpk_signedPreKeyNode_isTheAddDeviceNode() = runTest {
        val world = world()
        val result = replay(world)
        assertEquals(world.addMemberId, result.output.devices.getValue(member).signedPreKeyNodeId)
    }

    @Test
    fun deviceAddedWithoutSpk_signedPreKeyNode_isNull() = runTest {
        val world = world()
        val result = replay(world)
        assertEquals(null, result.output.devices.getValue(genesisDevice).signedPreKeyNodeId)
    }

    @Test
    fun setSignedPreKey_validSelfRotation_becomesCurrentSpkNode() = runTest {
        val world = world()
        val rotation = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature),
        )
        val result = replay(world)
        assertEquals(rotation, result.output.devices.getValue(member).signedPreKeyNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_signatureDoesNotVerify_isIgnored() = runTest {
        val world = world()
        val rotation = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70), invalidSignature),
        )
        val result = replay(world)
        assertEquals(world.addMemberId, result.output.devices.getValue(member).signedPreKeyNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_authorUnknownToTheFold_staysPendingWithoutEffect() = runTest {
        val world = world()
        val stranger = PeerId("dev-stranger")
        val rotation = world.chain.append(
            stranger, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature),
        )
        val result = replay(world)
        assertEquals(null, result.output.devices[stranger])
        assertEquals(world.addMemberId, result.output.devices.getValue(member).signedPreKeyNodeId)
        assertEquals(VerificationState.PENDING, result.verdicts[rotation])
    }

    @Test
    fun setSignedPreKey_byBannedDeviceAfterItsRemoval_isIgnored() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val rotation = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature),
        )
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertEquals(null, result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_rotationBeforeTheBan_isVerifiedAndTheDeviceStaysBanned() = runTest {
        val world = world()
        val rotation = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature),
        )
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_twoRotations_laterInCanonicalOrderWins() = runTest {
        val world = world()
        world.chain.append(member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature))
        val second = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(80), validSignature),
        )
        val result = replay(world)
        assertEquals(second, result.output.devices.getValue(member).signedPreKeyNodeId)
    }

    @Test
    fun setSignedPreKey_invalidLaterRotation_leavesEarlierValidOneCurrent() = runTest {
        val world = world()
        val first = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature),
        )
        world.chain.append(member, account, GlobalEventPayload.SetSignedPreKey(key(80), invalidSignature))
        val result = replay(world)
        assertEquals(first, result.output.devices.getValue(member).signedPreKeyNodeId)
    }

    @Test
    fun setSignedPreKey_rotatingOneDevice_leavesOtherDevicesUntouched() = runTest {
        val world = world()
        world.chain.append(member, account, GlobalEventPayload.SetSignedPreKey(key(70), validSignature))
        val result = replay(world)
        assertEquals(null, result.output.devices.getValue(genesisDevice).signedPreKeyNodeId)
    }

    @Test
    fun setSignedPreKey_keyShorterThanTheDevicesEncryptionKey_isIgnored() = runTest {
        val world = world()
        val rotation = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70).copyOf(16), validSignature),
        )
        val result = replay(world)
        assertEquals(world.addMemberId, result.output.devices.getValue(member).signedPreKeyNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_keyLongerThanTheDevicesEncryptionKey_isIgnored() = runTest {
        val world = world()
        val rotation = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(70) + byteArrayOf(1), validSignature),
        )
        val result = replay(world)
        assertEquals(world.addMemberId, result.output.devices.getValue(member).signedPreKeyNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(rotation))
    }

    @Test
    fun setSignedPreKey_wrongSizedRotation_doesNotBlockALaterCorrectlySizedOne() = runTest {
        val world = world()
        world.chain.append(member, account, GlobalEventPayload.SetSignedPreKey(key(70).copyOf(16), validSignature))
        val good = world.chain.append(
            member, account, GlobalEventPayload.SetSignedPreKey(key(80), validSignature),
        )
        val result = replay(world)
        assertEquals(good, result.output.devices.getValue(member).signedPreKeyNodeId)
    }

    @Test
    fun setSignedPreKey_wrongSizedRotationOfADeviceAddedWithoutSpk_isIgnored() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, GlobalEventPayload.SetSignedPreKey(key(70).copyOf(16), validSignature))
        val result = replay(world)
        assertEquals(null, result.output.devices.getValue(genesisDevice).signedPreKeyNodeId)
    }
}
