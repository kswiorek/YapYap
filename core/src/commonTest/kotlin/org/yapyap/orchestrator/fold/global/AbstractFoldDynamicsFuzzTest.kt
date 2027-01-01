package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.hasEntryShapeProblems
import org.yapyap.protocol.envelopes.hasMediaShapeProblems
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Dynamics fuzzer for the restart loop (§3/§6.2): drives the real core
 * ([foldToFixpoint]) with synthetic nodes and asserts the picked fixpoint always
 * has the planted attacker banned. Counters report the observed dynamics shape.
 */
private sealed interface FuzzKind {
    data class Ban(val target: Int) : FuzzKind
    data class Demote(val targetAcct: Int) : FuzzKind
    data class Grant(val targetAcct: Int) : FuzzKind
}

private data class FuzzWorld(
    val order: List<MessageId>,
    val nodes: Map<MessageId, FoldNode>,
    val ancestors: Map<MessageId, Set<MessageId>>,
    val genesis: GenesisInfo,
    val genesisKey: GenesisKey,
    val attacker: PeerId,
    /** What the attacker signed after its removal by the owner, or null when somebody else removed it. */
    val voidForgeries: Set<MessageId>?,
    /** An authentic node this version cannot read, and its child; null when the seed plants none. */
    val unsupportedNode: MessageId?,
    val unsupportedChild: MessageId?,
)

private object StubCrypto : FoldCrypto {
    override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = true
    override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean = true
}

private fun fuzzAccount(i: Int) = AccountId("fuzz-acct-$i")
private fun fuzzDevice(i: Int) = PeerId("fuzz-dev-$i")
private fun fuzzMetadata(name: String): GlobalEventPayload.UpdateAccountMetadata =
    GlobalEventPayload.UpdateAccountMetadata(
        entries = listOf(MetadataEntry("name", name), MetadataEntry("bio", "fuzz")),
        media = listOf(MediaEntry("avatar", MediaRef(FileId("b".repeat(64)), "image/png", 100, null))),
    )

private fun fuzzKey(i: Int, tag: Byte) = ByteArray(32) { j -> (i * 37 + j * 11 + tag).toByte() }.also {
    require(it.isNotEmpty())
}

private fun genWorld(seed: Int): FuzzWorld {
    val r = Random(seed)
    val nDevices = 3 + r.nextInt(4) // 3..6
    val nAccounts = 2 + r.nextInt(2) // 2..3
    // Device 0 = genesis device on account 0 = genesis (admin, irrevocable).
    val deviceAccount = (0 until nDevices).associateWith { if (it == 0) 0 else r.nextInt(nAccounts) }.toMutableMap()
    for (a in 1 until nAccounts) deviceAccount[r.nextInt(nDevices)] = a
    deviceAccount[0] = 0

    val admins = mutableSetOf(0)
    if (r.nextBoolean()) admins.add(1 + r.nextInt(nAccounts - 1))

    val world = FoldWorld()
    val order = world.order
    fun emit(
        author: Int,
        event: GlobalEventPayload?,
        anc: Set<MessageId>,
        unsupported: Boolean = false,
        senderAccount: Int = deviceAccount.getValue(author),
    ): MessageId = world.append(fuzzDevice(author), event, fuzzAccount(senderAccount), anc, unsupported)

    fun frontier(): Set<MessageId> = order.toSet()

    // Genesis + registration: every account added, every device key-added
    // (branch 3 shape; the stub oracle accepts all bindings).
    val genesisId = emit(
        0,
        GlobalEventPayload.AddAccount(fuzzAccount(0), fuzzKey(0, 1), "genesis"),
        emptySet(),
    )
    emit(
        0,
        GlobalEventPayload.AddDevice(
            accountId = fuzzAccount(0),
            deviceId = fuzzDevice(0),
            signingPublicKey = fuzzKey(0, 2),
            encryptionPublicKey = fuzzKey(0, 3),
            torEndpoint = TorEndpoint("fuzz-0.onion"),
            deviceType = DeviceType.DESKTOP,
            keySignature = fuzzKey(0, 4),
        ),
        frontier(),
    )
    for (a in 1 until nAccounts) {
        emit(0, GlobalEventPayload.AddAccount(fuzzAccount(a), fuzzKey(100 + a, 1), "a$a"), frontier())
    }
    for (d in 1 until nDevices) {
        val a = deviceAccount.getValue(d)
        emit(
            0,
            GlobalEventPayload.AddDevice(
                accountId = fuzzAccount(a),
                deviceId = fuzzDevice(d),
                signingPublicKey = fuzzKey(d, 2),
                encryptionPublicKey = fuzzKey(d, 3),
                torEndpoint = TorEndpoint("fuzz-$d.onion"),
                deviceType = DeviceType.DESKTOP,
                keySignature = fuzzKey(a, 4),
            ),
            frontier(),
        )
    }
    for (a in admins - 0) {
        emit(0, GlobalEventPayload.GrantAdmin(fuzzAccount(a)), frontier())
    }

    val attacker = 1 + r.nextInt(nDevices - 1)
    // Honest banner: an admin device, or a sibling of the attacker (own-account
    // path) — anything else would make the "honest" ban itself invalid.
    // Owner-device protection: an off-account admin cannot ban an owner-account
    // device, so an attacker on the genesis account is banned by a same-account
    // sibling (own-account path — device 0 always qualifies). Anything else would
    // make the "honest" ban itself invalid.
    // Device 0 (genesis account, always admin) guarantees a non-empty pool.
    val attackerAcct = deviceAccount.getValue(attacker)
    val bannerPool = if (attackerAcct == 0) {
        (0 until nDevices).filter { it != attacker && deviceAccount[it] == 0 }
    } else {
        (0 until nDevices).filter { (deviceAccount[it] ?: -1) in admins } +
                (0 until nDevices).filter { it != attacker && deviceAccount[it] == attackerAcct }
    }
    val banner = bannerPool.filter { it != attacker }.toSet().random(r)

    // Honest ban with full ancestry; the owner sometimes removes the attacker's whole account.
    val bannedByOwner = deviceAccount.getValue(banner) == 0 && attackerAcct != 0
    emit(
        banner,
        if (bannedByOwner && r.nextBoolean()) GlobalEventPayload.RemoveAccount(fuzzAccount(attackerAcct))
        else GlobalEventPayload.RemoveDevice(fuzzDevice(attacker)),
        frontier(),
    )

    // The honest devices rotate their prekeys with full ancestry.
    for (d in 0 until nDevices) {
        if (r.nextBoolean()) {
            emit(d, GlobalEventPayload.SetSignedPreKey(fuzzKey(d, 7), fuzzKey(d, 8)), frontier())
        }
    }

    // The forgeries below are concurrent with, never descendants of, the planted unreadable node.
    val stalePool = order.toList()

    // Sometimes the genesis device publishes an event of a kind this version cannot read, then a readable
    // event on top of it: the unreadable node must never fold, and nothing built on it may verify.
    var unsupportedNode: MessageId? = null
    var unsupportedChild: MessageId? = null
    if (r.nextInt(4) == 0) {
        unsupportedNode = emit(0, null, frontier(), unsupported = true)
        unsupportedChild = emit(0, GlobalEventPayload.SetSignedPreKey(fuzzKey(0, 7), fuzzKey(0, 8)), frontier())
    }

    // 0..4 forgeries with small stale ancestries (backdated/concurrent).
    repeat(r.nextInt(5)) {
        val stale = stalePool.shuffled(r).take(r.nextInt(stalePool.size + 1)).toSet()
        when (r.nextInt(180)) {
            // Counter-ban of the banner by the attacker.
            in 0 until 40 -> emit(attacker, GlobalEventPayload.RemoveDevice(fuzzDevice(banner)), stale)
            // Third-party ban by attacker.
            in 40 until 60 -> {
                val pool = (0 until nDevices).filter { it != attacker && it != banner }
                if (pool.isNotEmpty()) emit(
                    attacker,
                    GlobalEventPayload.RemoveDevice(fuzzDevice(pool.random(r))),
                    stale
                )
            }
            // Counter-demotion of the banner's account (or ban if genesis).
            in 60 until 75 -> {
                val bannerAcct = deviceAccount.getValue(banner)
                if (bannerAcct != 0) emit(attacker, GlobalEventPayload.RemoveAdmin(fuzzAccount(bannerAcct)), stale)
                else emit(attacker, GlobalEventPayload.RemoveDevice(fuzzDevice(banner)), stale)
            }
            // Counter-removal of any account but the owner's.
            in 150 until 165 -> emit(
                attacker,
                GlobalEventPayload.RemoveAccount(fuzzAccount(1 + r.nextInt(nAccounts - 1))),
                stale,
            )
            // The attacker revokes itself on top of a grant, to vouch for the grant before the honest ban does.
            in 165 until 180 -> {
                val grant = emit(attacker, GlobalEventPayload.GrantAdmin(fuzzAccount(r.nextInt(nAccounts))), stale)
                val self = when (r.nextInt(3)) {
                    0 -> GlobalEventPayload.RemoveDevice(fuzzDevice(attacker))
                    1 -> GlobalEventPayload.RemoveAdmin(fuzzAccount(attackerAcct))
                    else -> GlobalEventPayload.RemoveAccount(fuzzAccount(attackerAcct))
                }
                emit(attacker, self, stale + grant)
            }
            // Backdated grant by attacker.
            in 75 until 90 -> emit(attacker, GlobalEventPayload.GrantAdmin(fuzzAccount(r.nextInt(nAccounts))), stale)
            // Invalid owner handover (fail-closed shapes, all ignored whole — the owner
            // never moves): no successor, self-successor, unknown successor, or a
            // successor smuggled on a non-owner removal (poisons an otherwise valid
            // removal — the banner authorizes it, so only the smuggle guard kills it).
            // Stale or full ancestry; the oracle below pins the owner slot.
            in 100 until 110 -> {
                val ownerAcct = fuzzAccount(0)
                val attackerAcct = fuzzAccount(deviceAccount.getValue(attacker))
                val (target, succ, author) = when (r.nextInt(4)) {
                    0 -> Triple(ownerAcct, null, attacker)
                    1 -> Triple(ownerAcct, ownerAcct, attacker)
                    2 -> Triple(ownerAcct, fuzzAccount(900 + r.nextInt(100)), attacker)
                    else -> Triple(attackerAcct, ownerAcct, banner)
                }
                val anc = if (r.nextBoolean()) stale else frontier()
                emit(author, GlobalEventPayload.RemoveAccount(target, succ), anc)
            }
            // Signed-prekey rotation forged by any device on a stale ancestry: it must never
            // change who is banned or who owns the network.
            in 110 until 120 -> emit(
                r.nextInt(nDevices),
                GlobalEventPayload.SetSignedPreKey(fuzzKey(r.nextInt(50), 5), fuzzKey(r.nextInt(50), 6)),
                stale,
            )
            // Account metadata by any device: valid, ill-formed (duplicate key, null ref), or under a header
            // naming an account the author does not belong to. Only a well-formed update by a live device of
            // the header's own account may become the account's metadata node.
            // Device services published by any device on a stale ancestry: only a live device's own list may
            // become its services node, and it never changes who is banned or who owns the network.
            in 130 until 140 -> emit(
                r.nextInt(nDevices),
                GlobalEventPayload.SetDeviceServices(
                    listOf(DeviceService.IceServer(listOf("turn:fuzz${r.nextInt(10)}.example"), null, null)),
                ),
                stale,
            )
            // The network's policy file named by any device on a stale ancestry, sometimes not https: only an
            // effective admin's well-formed one may become the network's, and it never changes bans or the owner.
            in 140 until 150 -> emit(
                r.nextInt(nDevices),
                GlobalEventPayload.SetNetworkPolicySource(
                    if (r.nextInt(4) == 0) "http://fuzz.example/network.toml" else "https://fuzz${r.nextInt(10)}.example/n.toml",
                ),
                stale,
            )
            in 120 until 130 -> {
                val author = r.nextInt(nDevices)
                val header = if (r.nextInt(4) == 0) r.nextInt(nAccounts) else deviceAccount.getValue(author)
                val content = when (r.nextInt(3)) {
                    0 -> fuzzMetadata("fuzz-name-${r.nextInt(10)}")
                    1 -> GlobalEventPayload.UpdateAccountMetadata(
                        listOf(MetadataEntry("name", "a"), MetadataEntry("name", "b")),
                        emptyList(),
                    )

                    else -> GlobalEventPayload.UpdateAccountMetadata(
                        emptyList(),
                        listOf(MediaEntry("avatar", null)),
                    )
                }
                emit(author, content, stale, senderAccount = header)
            }
            // Sibling-revenge: attacker bans a same-account device.
            else -> {
                val sibs = (0 until nDevices).filter {
                    it != attacker && deviceAccount[it] == deviceAccount[attacker]
                }
                if (sibs.isNotEmpty()) emit(
                    attacker,
                    GlobalEventPayload.RemoveDevice(fuzzDevice(sibs.random(r))),
                    stale
                )
                else emit(attacker, GlobalEventPayload.RemoveDevice(fuzzDevice(banner)), stale)
            }
        }
    }
    return FuzzWorld(
        order = order,
        nodes = world.nodes,
        ancestors = world.ancestors,
        genesis = GenesisInfo(genesisId, fuzzAccount(0)),
        genesisKey = GenesisKey(fuzzDevice(0), fuzzKey(0, 2)),
        attacker = fuzzDevice(attacker),
        voidForgeries = (order - stalePool.toSet())
            .filterTo(HashSet()) { world.nodes.getValue(it).authorDeviceId == fuzzDevice(attacker) }
            .takeIf { bannedByOwner },
        unsupportedNode = unsupportedNode,
        unsupportedChild = unsupportedChild,
    )
}

class AbstractFoldDynamicsFuzzTest {
    @Test
    fun attacker_always_banned_in_maximal_fixpoint() = runTest {
        val seeds = 20000
        var oscillations = 0
        var maxWalks = 0
        var unsupportedPlanted = 0
        repeat(seeds) { seed ->
            val world = genWorld(seed)
            var walks = 0
            val result = foldToFixpoint(
                order = world.order,
                nodes = world.nodes,
                ancestors = world.ancestors,
                reachable = world.order.toSet(),
                genesis = world.genesis,
                genesisKey = world.genesisKey,
                crypto = StubCrypto,
                onOscillation = { oscillations++ },
                onWalk = { _, _ -> walks++ },
            )
            if (walks > maxWalks) maxWalks = walks
            if (world.attacker !in result.tombstonedDevices) {
                fail(
                    "seed $seed: attacker ${world.attacker} NOT banned in picked fixpoint " +
                            "bans=${result.bans} demotions=${result.demotions}",
                )
            }
            // Nothing the attacker signs after its removal by the owner changes who belongs to the network.
            world.voidForgeries?.let { forgeries ->
                val kept = world.order.filter { it !in forgeries }
                val without = foldToFixpoint(
                    order = kept,
                    nodes = world.nodes.filterKeys { it !in forgeries },
                    ancestors = world.ancestors.filterKeys { it !in forgeries }.mapValues { (_, seen) -> seen - forgeries },
                    reachable = kept.toSet(),
                    genesis = world.genesis,
                    genesisKey = world.genesisKey,
                    crypto = StubCrypto,
                )
                if (without.output != result.output) {
                    fail("seed $seed: forgeries after the owner's removal took effect: ${result.output} vs ${without.output}")
                }
            }
            for (device in result.output.devices.values) {
                if (device.accountId !in result.output.accounts) {
                    fail("seed $seed: ${device.deviceId} is active on the removed account ${device.accountId}")
                }
            }
            // The owner slot is never empty and never leaves the genesis account
            // (the owner is irrevocable by others).
            if (result.output.ownerAccountId != fuzzAccount(0)) {
                fail("seed $seed: owner slot moved or empty: ${result.output.ownerAccountId}")
            }
            if (result.output.accounts[fuzzAccount(0)]?.role != AccountRole.OWNER) {
                fail("seed $seed: genesis account lost the OWNER role")
            }
            val unsupported = world.unsupportedNode
            val child = world.unsupportedChild
            if (unsupported != null && child != null) {
                unsupportedPlanted++
                val ancestorsVerified =
                    world.ancestors.getValue(unsupported).all { result.verdicts[it] == VerificationState.VERIFIED }
                if (ancestorsVerified && result.verdicts[unsupported] != VerificationState.UNSUPPORTED) {
                    fail("seed $seed: authentic unreadable node got ${result.verdicts[unsupported]}")
                }
                if (result.verdicts[unsupported] == VerificationState.VERIFIED ||
                    result.verdicts[child] == VerificationState.VERIFIED
                ) {
                    fail("seed $seed: an unreadable node or its child was verified")
                }
            }
            // A metadata node is applied only as a VERIFIED, well-formed update that names the account it sits on.
            for ((accountId, account) in result.output.accounts) {
                val metadataNode = account.metadataNodeId ?: continue
                val node = world.nodes.getValue(metadataNode)
                val update = node.event as? GlobalEventPayload.UpdateAccountMetadata
                    ?: fail("seed $seed: account $accountId metadata node is not an update")
                if (node.senderAccountId != accountId) {
                    fail("seed $seed: account $accountId took metadata whose header names ${node.senderAccountId}")
                }
                if (result.verdicts[metadataNode] != VerificationState.VERIFIED) {
                    fail("seed $seed: account $accountId metadata node is ${result.verdicts[metadataNode]}")
                }
                if (update.entries.hasEntryShapeProblems(allowNullValues = false) ||
                    update.media.hasMediaShapeProblems(allowNullRefs = false)
                ) {
                    fail("seed $seed: account $accountId took an ill-formed metadata update")
                }
            }
            for ((deviceId, device) in result.output.devices) {
                val servicesNode = device.servicesNodeId?.let { world.nodes.getValue(it) } ?: continue
                if (servicesNode.authorDeviceId != deviceId) {
                    fail("seed $seed: device $deviceId took services published by ${servicesNode.authorDeviceId}")
                }
            }
            result.output.networkPolicySourceNodeId?.let { sourceNode ->
                val source = world.nodes.getValue(sourceNode).event as? GlobalEventPayload.SetNetworkPolicySource
                    ?: fail("seed $seed: the policy source node is not a SetNetworkPolicySource")
                if (result.verdicts[sourceNode] != VerificationState.VERIFIED) {
                    fail("seed $seed: the policy source node is ${result.verdicts[sourceNode]}")
                }
                if (source.url.isNotEmpty() && !source.url.startsWith("https://")) {
                    fail("seed $seed: the network took a policy source that is not https")
                }
            }
            for ((deviceId, device) in result.output.devices) {
                val spkNode = device.signedPreKeyNodeId?.let { world.nodes.getValue(it) } ?: continue
                if (spkNode.event is GlobalEventPayload.SetSignedPreKey && spkNode.authorDeviceId != deviceId) {
                    fail("seed $seed: device $deviceId took a signed prekey rotated by ${spkNode.authorDeviceId}")
                }
            }
        }
        println("dynamics-fuzz: $seeds seeds, oscillations=$oscillations maxWalks=$maxWalks")
        assertTrue(oscillations > 0, "expected some oscillations (counter-ban seeds)")
        assertTrue(unsupportedPlanted > 0, "expected some seeds with an unreadable node")
    }
}
