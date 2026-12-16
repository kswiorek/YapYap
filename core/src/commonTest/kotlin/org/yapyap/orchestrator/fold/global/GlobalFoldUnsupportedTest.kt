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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class GlobalFoldUnsupportedTest {

    private val account = AccountId("acct")
    private val genesisDevice = PeerId("dev-genesis")
    private val member = PeerId("dev-member")

    private object AcceptingCrypto : FoldCrypto {
        override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = true
        override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean = true
    }

    /** Rejects every signature over [forged]'s bytes, accepts the rest. */
    private class RejectingCrypto(private val forged: ByteArray) : FoldCrypto {
        override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean =
            !msg.contentEquals(forged)

        override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean = true
    }

    private class Chain {
        val order = ArrayList<MessageId>()
        val nodes = HashMap<MessageId, FoldNode>()
        val ancestors = HashMap<MessageId, Set<MessageId>>()

        fun append(
            author: PeerId,
            accountId: AccountId,
            event: GlobalEventPayload?,
            unsupported: Boolean = false,
            signingBytes: ByteArray = byteArrayOf(2),
        ): MessageId {
            val id = MessageId(Uuid.random())
            val anc = order.toSet()
            order.add(id)
            nodes[id] = FoldNode(
                id = id,
                authorDeviceId = author,
                senderAccountId = accountId,
                prevIds = order.dropLast(1).takeLast(1),
                authorSignature = byteArrayOf(1),
                signingBytes = signingBytes,
                event = event,
                unsupported = unsupported,
                derivationOk = true,
            )
            ancestors[id] = anc
            return id
        }
    }

    private fun key(tag: Int) = ByteArray(32) { (tag + it).toByte() }

    private fun addDevice(device: PeerId) = GlobalEventPayload.AddDevice(
        accountId = account,
        deviceId = device,
        signingPublicKey = key(device.id.length),
        encryptionPublicKey = key(50),
        torEndpoint = TorEndpoint("d.onion"),
        deviceType = DeviceType.DESKTOP,
        keySignature = byteArrayOf(1),
        signedPreKeyId = null,
        signedPreKeyPublicKey = null,
        signedPreKeySignature = null,
    )

    private class World(val chain: Chain, val genesisId: MessageId)

    private fun world(): World {
        val chain = Chain()
        val genesisId = chain.append(genesisDevice, account, GlobalEventPayload.AddAccount(account, key(1), "owner"))
        chain.append(genesisDevice, account, addDevice(genesisDevice))
        return World(chain, genesisId)
    }

    private suspend fun replay(world: World, crypto: FoldCrypto = AcceptingCrypto): ReplayResult = foldToFixpoint(
        order = world.chain.order,
        nodes = world.chain.nodes,
        ancestors = world.chain.ancestors,
        reachable = world.chain.order.toSet(),
        genesis = GenesisInfo(world.genesisId, account),
        genesisKey = GenesisKey(genesisDevice, key(genesisDevice.id.length)),
        crypto = crypto,
    )

    @Test
    fun replay_unsupportedNode_getsUnsupportedVerdictAndIsNotFolded() = runTest {
        val world = world()
        val unsupported = world.chain.append(genesisDevice, account, event = null, unsupported = true)

        val result = replay(world)

        assertEquals(VerificationState.UNSUPPORTED, result.verdicts.getValue(unsupported))
    }

    @Test
    fun replay_childOfUnsupportedNode_staysPendingNotRejected() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, event = null, unsupported = true)
        val child = world.chain.append(genesisDevice, account, addDevice(member))

        val result = replay(world)

        assertEquals(VerificationState.PENDING, result.verdicts[child])
        assertNull(result.output.devices[member])
    }

    @Test
    fun replay_nodeBecomesReadable_isFoldedAndReleasesDescendants() = runTest {
        val world = world()
        val node = world.chain.append(genesisDevice, account, event = null, unsupported = true)
        val child = world.chain.append(genesisDevice, account, addDevice(PeerId("dev-child")))
        world.chain.nodes[node] = world.chain.nodes.getValue(node).copy(event = addDevice(member), unsupported = false)

        val result = replay(world)

        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(node))
        assertNotNull(result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(child))
    }

    @Test
    fun replay_unsupportedNodeWithBadSignature_isRejectedAndHoldsDescendantsBack() = runTest {
        val world = world()
        val forged = byteArrayOf(9)
        val node = world.chain.append(genesisDevice, account, event = null, unsupported = true, signingBytes = forged)
        val child = world.chain.append(genesisDevice, account, addDevice(member))

        val result = replay(world, RejectingCrypto(forged))

        assertEquals(VerificationState.REJECTED, result.verdicts.getValue(node))
        assertEquals(VerificationState.PENDING, result.verdicts[child])
        assertNull(result.output.devices[member])
    }

    @Test
    fun replay_unsupportedNodeWithUnresolvableAuthor_isPending() = runTest {
        val world = world()
        val node = world.chain.append(PeerId("dev-stranger"), account, event = null, unsupported = true)

        val result = replay(world)

        assertEquals(VerificationState.PENDING, result.verdicts.getValue(node))
    }

    @Test
    fun replay_nullEventWithoutUnsupportedFlag_isRejected() = runTest {
        val world = world()
        val node = world.chain.append(genesisDevice, account, event = null)

        val result = replay(world)

        assertEquals(VerificationState.REJECTED, result.verdicts.getValue(node))
    }
}
