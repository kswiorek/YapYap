package org.yapyap.orchestrator.fold.global

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.uuid.Uuid

/** Accepts every author signature; a binding verifies when its signature starts with 1. */
internal object SignatureFirstByteCrypto : FoldCrypto {
    override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = true
    override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean =
        sig.firstOrNull() == 1.toByte()
}

/**
 * Synthetic input for the pure fold: nodes with made-up ids and keys, placed in any order over any ancestry.
 * A new instance is empty; [standard] is the small network the rule tests start from.
 */
internal class FoldWorld {
    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, FoldNode>()
    val ancestors = HashMap<MessageId, Set<MessageId>>()
    private val accountOf = HashMap<PeerId, AccountId>()

    /** Appends to [order]; by default the node follows everything already there. */
    fun append(
        author: PeerId,
        event: GlobalEventPayload?,
        account: AccountId = accountOf[author] ?: OWNER,
        ancestry: Set<MessageId> = order.toSet(),
        unsupported: Boolean = false,
        signingBytes: ByteArray = byteArrayOf(2),
    ): MessageId = detached(author, event, ancestry, account, unsupported, signingBytes).also { order.add(it) }

    /** A node that is not in [order]: the caller places it, so siblings can share one ancestry. */
    fun detached(
        author: PeerId,
        event: GlobalEventPayload?,
        ancestry: Set<MessageId>,
        account: AccountId = accountOf[author] ?: OWNER,
        unsupported: Boolean = false,
        signingBytes: ByteArray = byteArrayOf(2),
    ): MessageId {
        val id = MessageId(Uuid.random())
        nodes[id] = FoldNode(
            id = id,
            authorDeviceId = author,
            senderAccountId = account,
            prevIds = ancestry.toList(),
            authorSignature = byteArrayOf(1),
            signingBytes = signingBytes,
            event = event,
            unsupported = unsupported,
            derivationOk = true,
        )
        ancestors[id] = ancestry
        return id
    }

    /** Folds [order] with the first node as genesis, authored by the genesis device. */
    suspend fun fold(
        order: List<MessageId> = this.order,
        crypto: FoldCrypto = SignatureFirstByteCrypto,
    ): ReplayResult {
        val genesis = nodes.getValue(order.first())
        return foldToFixpoint(
            order = order,
            nodes = nodes,
            ancestors = ancestors,
            reachable = order.toSet(),
            genesis = GenesisInfo(genesis.id, genesis.senderAccountId),
            genesisKey = GenesisKey(genesis.authorDeviceId, key(genesis.authorDeviceId.id.length)),
            crypto = crypto,
        )
    }

    fun addDevice(
        device: PeerId,
        account: AccountId = OWNER,
        signedPreKey: ByteArray? = null,
    ): GlobalEventPayload.AddDevice {
        accountOf[device] = account
        return GlobalEventPayload.AddDevice(
            accountId = account,
            deviceId = device,
            signingPublicKey = key(device.id.length),
            encryptionPublicKey = key(50),
            torEndpoint = TorEndpoint("d.onion"),
            deviceType = DeviceType.DESKTOP,
            keySignature = VALID_SIGNATURE,
            signedPreKeyId = signedPreKey?.let { "spk" },
            signedPreKeyPublicKey = signedPreKey,
            signedPreKeySignature = signedPreKey?.let { VALID_SIGNATURE },
        )
    }

    /** A second account, added and keyed by the genesis device, with [OTHER_DEVICE]. */
    fun addOtherAccount() {
        append(GENESIS_DEVICE, GlobalEventPayload.AddAccount(OTHER, key(2), "other"), account = OTHER)
        append(GENESIS_DEVICE, addDevice(OTHER_DEVICE, OTHER), account = OTHER)
    }

    companion object {
        val OWNER = AccountId("acct")
        val OTHER = AccountId("acct-other")
        val GENESIS_DEVICE = PeerId("dev-genesis")
        val MEMBER_DEVICE = PeerId("dev-member")
        val OTHER_DEVICE = PeerId("dev-other")

        val VALID_SIGNATURE = byteArrayOf(1)
        val INVALID_SIGNATURE = byteArrayOf(0)

        fun key(tag: Int) = ByteArray(32) { (tag + it).toByte() }

        /** The owner account with its genesis device and a second device, [MEMBER_DEVICE]. */
        fun standard(memberSignedPreKey: ByteArray? = null): FoldWorld {
            val world = FoldWorld()
            world.append(GENESIS_DEVICE, GlobalEventPayload.AddAccount(OWNER, key(1), "owner"))
            world.append(GENESIS_DEVICE, world.addDevice(GENESIS_DEVICE))
            world.append(GENESIS_DEVICE, world.addDevice(MEMBER_DEVICE, signedPreKey = memberSignedPreKey))
            return world
        }
    }
}
