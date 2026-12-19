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
import org.yapyap.protocol.envelopes.PushTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** `SetPushTarget` in the fold core: the author device is the subject, the latest valid event wins. */
class GlobalFoldPushTargetTest {

    private val account = AccountId("acct")
    private val genesisDevice = PeerId("dev-genesis")
    private val member = PeerId("dev-member")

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

    private fun addDevice(device: PeerId) = GlobalEventPayload.AddDevice(
        accountId = account,
        deviceId = device,
        signingPublicKey = key(device.id.length),
        encryptionPublicKey = key(50),
        torEndpoint = TorEndpoint("d.onion"),
        deviceType = DeviceType.ANDROID,
        keySignature = validSignature,
    )

    private fun fcmTarget(token: String = "token") =
        GlobalEventPayload.SetPushTarget(PushTarget.Fcm(genesisDevice, token))

    private class World(val chain: Chain, val genesisId: MessageId)

    private fun world(): World {
        val chain = Chain()
        val genesisId = chain.append(genesisDevice, account, GlobalEventPayload.AddAccount(account, key(1), "owner"))
        chain.append(genesisDevice, account, addDevice(genesisDevice))
        chain.append(genesisDevice, account, addDevice(member))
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
    fun setPushTarget_byActiveDevice_becomesItsPushTargetNode() = runTest {
        val world = world()
        val target = world.chain.append(member, account, fcmTarget())
        val result = replay(world)
        assertEquals(target, result.output.devices.getValue(member).pushTargetNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(target))
    }

    @Test
    fun setPushTarget_noEvent_pushTargetNodeIsNull() = runTest {
        val result = replay(world())
        assertNull(result.output.devices.getValue(member).pushTargetNodeId)
    }

    @Test
    fun setPushTarget_clearingAfterATarget_isThePushTargetNode() = runTest {
        val world = world()
        world.chain.append(member, account, fcmTarget())
        val clearing = world.chain.append(member, account, GlobalEventPayload.SetPushTarget(null))
        val result = replay(world)
        assertEquals(clearing, result.output.devices.getValue(member).pushTargetNodeId)
    }

    @Test
    fun setPushTarget_unknownKind_isVerifiedAndDoesNotHoldBackLaterEvents() = runTest {
        val world = world()
        val unknown = world.chain.append(
            member, account, GlobalEventPayload.SetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2))),
        )
        val later = world.chain.append(member, account, fcmTarget())
        val result = replay(world)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(unknown))
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(later))
        assertEquals(later, result.output.devices.getValue(member).pushTargetNodeId)
    }

    @Test
    fun setPushTarget_unknownKindAfterATarget_isThePushTargetNode() = runTest {
        val world = world()
        world.chain.append(member, account, fcmTarget())
        val unknown = world.chain.append(
            member, account, GlobalEventPayload.SetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2))),
        )
        val result = replay(world)
        assertEquals(unknown, result.output.devices.getValue(member).pushTargetNodeId)
    }

    @Test
    fun setPushTarget_concurrentPair_laterInCanonicalOrderWinsAndSwappingTheOrderSwapsTheWinner() = runTest {
        val world = world()
        val frontier = world.chain.order.toSet()
        val a = world.chain.detached(member, account, fcmTarget("a"), frontier)
        val b = world.chain.detached(member, account, fcmTarget("b"), frontier)
        val forward = replay(world, world.chain.order + listOf(a, b))
        val backward = replay(world, world.chain.order + listOf(b, a))
        assertEquals(b, forward.output.devices.getValue(member).pushTargetNodeId)
        assertEquals(a, backward.output.devices.getValue(member).pushTargetNodeId)
    }

    @Test
    fun setPushTarget_andDeviceServices_areTrackedApart() = runTest {
        val world = world()
        val target = world.chain.append(member, account, fcmTarget())
        val services = world.chain.append(
            member,
            account,
            GlobalEventPayload.SetDeviceServices(
                listOf(DeviceService.PushGateway(FcmClientConfig("p", "1:2:android:3", "k", "2"), null)),
            ),
        )
        val result = replay(world)
        val device = result.output.devices.getValue(member)
        assertEquals(target, device.pushTargetNodeId)
        assertEquals(services, device.servicesNodeId)
    }

    @Test
    fun setPushTarget_authorUnknownToTheFold_staysPendingWithoutEffect() = runTest {
        val world = world()
        val stranger = PeerId("dev-stranger")
        val target = world.chain.append(stranger, account, fcmTarget())
        val result = replay(world)
        assertNull(result.output.devices[stranger])
        assertEquals(VerificationState.PENDING, result.verdicts[target])
    }

    @Test
    fun setPushTarget_byBannedDeviceAfterItsRemoval_isIgnored() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val target = world.chain.append(member, account, fcmTarget())
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertNull(result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(target))
    }

    @Test
    fun setPushTarget_backdatedByBannedDevice_leavesTheDeviceBannedWithoutTarget() = runTest {
        val world = world()
        val frontier = world.chain.order.toSet()
        val ban = world.chain.detached(genesisDevice, account, GlobalEventPayload.RemoveDevice(member), frontier)
        val backdated = world.chain.detached(member, account, fcmTarget(), frontier)
        val result = replay(world, world.chain.order + listOf(backdated, ban))
        assertEquals(setOf(member), result.tombstonedDevices)
        assertNull(result.output.devices[member])
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(backdated))
    }
}
