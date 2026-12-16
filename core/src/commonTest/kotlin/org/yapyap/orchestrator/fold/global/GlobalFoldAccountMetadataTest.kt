package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class GlobalFoldAccountMetadataTest {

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

    private fun metadata(name: String = "Ada") = GlobalEventPayload.UpdateAccountMetadata(
        entries = listOf(MetadataEntry("name", name)),
        media = listOf(MediaEntry("avatar", mediaRef())),
    )

    private fun mediaRef() = MediaRef(FileId("a".repeat(64)), "image/png", 100, null)

    private class World(val chain: Chain, val genesisId: MessageId)

    private fun world(): World {
        val chain = Chain()
        val genesisId = chain.append(genesisDevice, account, GlobalEventPayload.AddAccount(account, key(1), "owner"))
        chain.append(genesisDevice, account, addDevice(genesisDevice, account))
        chain.append(genesisDevice, account, addDevice(member, account))
        return World(chain, genesisId)
    }

    /** [world] plus a second account, added and keyed by the genesis device, with its own device. */
    private fun worldWithOtherAccount(): World {
        val world = world()
        world.chain.append(genesisDevice, otherAccount, GlobalEventPayload.AddAccount(otherAccount, key(2), "other"))
        world.chain.append(genesisDevice, otherAccount, addDevice(otherDevice, otherAccount))
        return world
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
    fun metadata_twoSequentialUpdates_latestIsTheCurrentNode() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, metadata("Ada"))
        val latest = world.chain.append(genesisDevice, account, metadata("Grace"))
        val result = replay(world)
        assertEquals(latest, result.output.accounts.getValue(account).metadataNodeId)
    }

    @Test
    fun metadata_twoSequentialUpdates_bothVerified() = runTest {
        val world = world()
        val first = world.chain.append(genesisDevice, account, metadata("Ada"))
        val second = world.chain.append(genesisDevice, account, metadata("Grace"))
        val result = replay(world)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(first))
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(second))
    }

    @Test
    fun metadata_concurrentPair_laterInCanonicalOrderWinsAndSwappingTheOrderSwapsTheWinner() = runTest {
        val world = world()
        val frontier = world.chain.order.toSet()
        val a = world.chain.detached(genesisDevice, account, metadata("Ada"), frontier)
        val b = world.chain.detached(genesisDevice, account, metadata("Grace"), frontier)
        val forward = replay(world, world.chain.order + listOf(a, b))
        val backward = replay(world, world.chain.order + listOf(b, a))
        assertEquals(b, forward.output.accounts.getValue(account).metadataNodeId)
        assertEquals(a, backward.output.accounts.getValue(account).metadataNodeId)
    }

    @Test
    fun metadata_duplicateKey_isVerifiedAndNotApplied() = runTest {
        assertIllFormedUpdateIgnored(
            GlobalEventPayload.UpdateAccountMetadata(
                entries = listOf(MetadataEntry("name", "Ada"), MetadataEntry("name", "Grace")),
                media = emptyList(),
            ),
        )
    }

    @Test
    fun metadata_blankName_isVerifiedAndNotApplied() = runTest {
        assertIllFormedUpdateIgnored(
            GlobalEventPayload.UpdateAccountMetadata(
                entries = listOf(MetadataEntry("name", "   ")),
                media = emptyList(),
            ),
        )
    }

    @Test
    fun metadata_nullValue_isVerifiedAndNotApplied() = runTest {
        assertIllFormedUpdateIgnored(
            GlobalEventPayload.UpdateAccountMetadata(
                entries = listOf(MetadataEntry("bio", null)),
                media = emptyList(),
            ),
        )
    }

    @Test
    fun metadata_mediaWithNullRef_isVerifiedAndNotApplied() = runTest {
        assertIllFormedUpdateIgnored(
            GlobalEventPayload.UpdateAccountMetadata(
                entries = emptyList(),
                media = listOf(MediaEntry("avatar", null)),
            ),
        )
    }

    @Test
    fun metadata_updateByBannedDeviceAfterItsRemoval_isNotApplied() = runTest {
        val world = world()
        world.chain.append(genesisDevice, account, GlobalEventPayload.RemoveDevice(member))
        val update = world.chain.append(member, account, metadata("Grace"))
        val result = replay(world)
        assertEquals(setOf(member), result.tombstonedDevices)
        assertNull(result.output.accounts.getValue(account).metadataNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(update))
    }

    @Test
    fun metadata_updateAfterAccountRemoval_isNotAppliedAndAccountIsAbsent() = runTest {
        val world = worldWithOtherAccount()
        world.chain.append(genesisDevice, otherAccount, GlobalEventPayload.RemoveAccount(otherAccount))
        val update = world.chain.append(otherDevice, otherAccount, metadata("Grace"))
        val result = replay(world)
        assertFalse(result.output.accounts.containsKey(otherAccount))
        // The carried tombstone voids the removed account's device add on the restart walk, so the
        // device no longer resolves: its later nodes wait PENDING, like any other kind.
        assertEquals(VerificationState.PENDING, result.verdicts.getValue(update))
    }

    @Test
    fun metadata_authoredByDeviceOfAnotherAccount_isNotAppliedToEither() = runTest {
        val world = worldWithOtherAccount()
        val update = world.chain.append(otherDevice, account, metadata("Grace"))
        val result = replay(world)
        assertNull(result.output.accounts.getValue(account).metadataNodeId)
        assertNull(result.output.accounts.getValue(otherAccount).metadataNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(update))
    }

    @Test
    fun metadata_noUpdate_metadataNodeIsNull() = runTest {
        val world = world()
        val result = replay(world)
        assertNull(result.output.accounts.getValue(account).metadataNodeId)
    }

    private suspend fun assertIllFormedUpdateIgnored(illFormed: GlobalEventPayload.UpdateAccountMetadata) {
        val world = world()
        val valid = world.chain.append(genesisDevice, account, metadata("Ada"))
        val bad = world.chain.append(genesisDevice, account, illFormed)
        val result = replay(world)
        assertEquals(valid, result.output.accounts.getValue(account).metadataNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(bad))
    }
}
