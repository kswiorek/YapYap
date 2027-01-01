package org.yapyap.orchestrator.fold.global

import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.hasEntryShapeProblems
import org.yapyap.protocol.envelopes.hasMediaShapeProblems

/**
 * Pure fold core of the global control room (§2–§3, see docs/diagrams/fold diagram.mmd).
 *
 * Inputs carry only what the gates decide on (ids, authorship, signatures,
 * bindings, verification keys); display data stays out of the shadow state —
 * the projector resolves commit material via the defining node ids the core
 * outputs. Decoupled from storage and crypto ([FoldCrypto] oracles) so the
 * dynamics fuzzer drives the exact production logic with synthetic nodes.
 */

/**
 * One fold input node. An [unsupported] node is one this version cannot read (an unknown
 * event kind, body version or node type): judged on its header and signature like any node, then
 * UNSUPPORTED instead of folded; its descendants wait PENDING until an upgrade lets the next fold
 * read it. Otherwise a null [event] is a proven
 * forgery (undecodable bytes of a known kind, or a wrong payload type) — REJECTED, poisoning
 * structural descendants.
 */
internal data class FoldNode(
    val id: MessageId,
    val authorDeviceId: PeerId,
    val senderAccountId: AccountId,
    val prevIds: List<MessageId>,
    val authorSignature: ByteArray?,
    val signingBytes: ByteArray,
    val event: GlobalEventPayload?,
    val unsupported: Boolean,
    /** Self-certifying id-derivation assertion, precomputed by the adapter. */
    val derivationOk: Boolean,
)

/** Signature oracles the fold needs — the only crypto surface of the core. */
internal interface FoldCrypto {
    suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean
    suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean
}

/** Chain-derived account projection (tombstones tracked separately). */
internal data class FoldAccount(
    val accountId: AccountId,
    val accountSigningPublicKey: ByteArray,
    val role: AccountRole,
    val status: IdentityStatus,
    /** Defining `AddAccount` node — the material source for the projector's commit. */
    val nodeId: MessageId,
    /**
     * The last applied `UpdateAccountMetadata` in canonical order — the source of the account's
     * name, fields and media at commit — or null when none applied (the `AddAccount` name stands).
     */
    val metadataNodeId: MessageId? = null,
)

/** Chain-derived device projection (tombstones tracked separately). */
internal data class FoldDevice(
    val deviceId: PeerId,
    val accountId: AccountId,
    val status: IdentityStatus,
    /** The type its `AddDevice` declared; a `HEADLESS` relay does not make its account a valid successor. */
    val deviceType: DeviceType,
    /** Author device of the validating `AddDevice` (cascade-ban source set, §3). */
    val addedBy: PeerId,
    /** Branch-1 own-device adds only — the cascade-ban source set. */
    val branch1: Boolean,
    /** Defining `AddDevice` node (commit material source). */
    val nodeId: MessageId,
    /**
     * Node carrying the device's current signed prekey: the last valid `SetSignedPreKey` in
     * canonical order, else the defining `AddDevice` when it carries the SPK trio, else null.
     */
    val signedPreKeyNodeId: MessageId?,
    /** Node carrying the device's offered services: the last valid `SetDeviceServices` in canonical order, or null. */
    val servicesNodeId: MessageId?,
    /**
     * The last valid `SetPushTarget` in canonical order, the source of the device's push target at commit, or null
     * when none applied (it has none).
     */
    val pushTargetNodeId: MessageId? = null,
)

internal data class FoldOutput(
    val accounts: Map<AccountId, FoldAccount>,
    val devices: Map<PeerId, FoldDevice>,
    /** The single ACTIVE OWNER account, or null pre-genesis (the slot is never empty after). */
    val ownerAccountId: AccountId?,
    /** The last valid `SetNetworkPolicySource` in canonical order, or null when none applied (the upstream default). */
    val networkPolicySourceNodeId: MessageId? = null,
)

/** Genesis root: the empty-`prevIds` `AddAccount` the DAG grew from. */
internal data class GenesisInfo(val nodeId: MessageId, val accountId: AccountId)

/** Genesis device's signing key — resolves genesis authorship before any device exists. */
internal data class GenesisKey(val deviceId: PeerId, val signingPublicKey: ByteArray)

internal data class ReplayResult(
    val output: FoldOutput,
    val verdicts: Map<MessageId, VerificationState>,
    val tombstonedAccounts: Set<AccountId>,
    val tombstonedDevices: Set<PeerId>,
    /** Banned device → every node that seals it: its own bans and the removals of its account. */
    val bans: Map<PeerId, Set<MessageId>>,
    /** Demoted account → every demotion node, each sealing the admin acts before it. */
    val demotions: Map<AccountId, Set<MessageId>>,
)

/**
 * The revocation footprint of one walk — the restart loop's fixpoint key. Defining
 * nodes included: seals need the revocation's ancestry.
 */
internal data class RevocationState(
    val bans: Map<PeerId, Set<MessageId>>,
    val demotions: Map<AccountId, Set<MessageId>>,
    val tombstonedAccounts: Set<AccountId>,
)

/**
 * Oscillation selection: most revocations in effect wins (contested principal
 * loses, §1); ties break by canonical node order. Deterministic, hence universal.
 * Counts revoked principals, not nodes: repeating a revocation gains nothing.
 */
private val revocationRank = compareBy<ReplayResult>(
    { it.bans.size + it.demotions.size + it.tombstonedAccounts.size },
    { (it.bans.values + it.demotions.values).flatten().map { node -> node.toString() }.sorted().joinToString() },
)

/**
 * Restart loop over carried revocations. A repeated revocation-state means the
 * walks cycle: keep the maximal-revocation fixpoint. Pure function of the inputs.
 */
internal suspend fun foldToFixpoint(
    order: List<MessageId>,
    nodes: Map<MessageId, FoldNode>,
    ancestors: Map<MessageId, Set<MessageId>>,
    reachable: Set<MessageId>,
    genesis: GenesisInfo?,
    genesisKey: GenesisKey?,
    crypto: FoldCrypto,
    onOscillation: () -> Unit = {},
    onWalk: (walkIndex: Int, result: ReplayResult) -> Unit = { _, _ -> },
): ReplayResult {
    val history = LinkedHashMap<RevocationState, ReplayResult>()
    var carried = RevocationState(emptyMap(), emptyMap(), emptySet())
    var current = replayFold(
        order, nodes, ancestors, reachable, genesis, genesisKey, crypto,
        carried.bans, carried.demotions, carried.tombstonedAccounts,
    )
    var walkIndex = 0
    onWalk(walkIndex, current)
    while (true) {
        val found = RevocationState(current.bans, current.demotions, current.tombstonedAccounts)
        if (found == carried) break
        if (found in history) {
            current = (history.values + current).maxWithOrNull(revocationRank) ?: current
            onOscillation()
            break
        }
        history[found] = current
        carried = found
        current = replayFold(
            order, nodes, ancestors, reachable, genesis, genesisKey, crypto,
            carried.bans, carried.demotions, carried.tombstonedAccounts,
        )
        walkIndex++
        onWalk(walkIndex, current)
    }
    return current
}

/**
 * What a relay (`HEADLESS`) may author: its own prekey and services, and the recovery `AddDevice` it only carries,
 * since the account key signed that one. Everything else it signs is stored and has no effect.
 */
private fun isRelayEvent(event: GlobalEventPayload): Boolean = when (event) {
    is GlobalEventPayload.SetSignedPreKey, is GlobalEventPayload.SetDeviceServices -> true
    is GlobalEventPayload.AddDevice -> event.keySignature != null
    else -> false
}

/** One replay walk into shadow state. Unreachable or not-all-ancestors-VERIFIED = PENDING. */
internal suspend fun replayFold(
    order: List<MessageId>,
    nodes: Map<MessageId, FoldNode>,
    ancestors: Map<MessageId, Set<MessageId>>,
    reachable: Set<MessageId>,
    genesis: GenesisInfo?,
    genesisKey: GenesisKey?,
    crypto: FoldCrypto,
    carriedBans: Map<PeerId, Set<MessageId>>,
    carriedDemotions: Map<AccountId, Set<MessageId>>,
    carriedTombstonedAccounts: Set<AccountId>,
): ReplayResult {
    val accounts = LinkedHashMap<AccountId, FoldAccount>()
    val devices = LinkedHashMap<PeerId, FoldDevice>()
    // The owner slot: the genesis account initially, moved only by its own handover.
    // Irrevocable by others — the network's repair path (mirrors the room tier's slot).
    var owner: AccountId? = null
    var networkPolicySource: MessageId? = null
    // Validated (signer, account) AddAccount links — the branch-2 onboarding proof.
    val sponsorKeys = HashMap<Pair<PeerId, AccountId>, ByteArray>()
    val verdicts = HashMap<MessageId, VerificationState>()
    val walkBans = LinkedHashMap<PeerId, MutableSet<MessageId>>()
    val walkDemotions = LinkedHashMap<AccountId, MutableSet<MessageId>>()
    // Accounts that were admins when removed, by the removal: a concurrent mutual revoker still has authority.
    val removedAdmins = HashMap<AccountId, MessageId>()
    // Accounts that handed the owner slot over. Their own handover seals them, and no admin may seal it out.
    val formerOwners = HashSet<AccountId>()
    val ignoredAddDevices = HashSet<PeerId>()
    // Structural descendants of crypto-REJECTED nodes: excluded from the fold (PENDING).
    val poisoned = HashSet<MessageId>()
    // Canonical positions, for the seal order gate below.
    val positionOf = HashMap<MessageId, Int>(order.size)
    for ((index, id) in order.withIndex()) positionOf[id] = index

    // An account removal seals like a ban of each of its devices.
    fun sealDevicesOf(target: AccountId, removal: MessageId) {
        for ((deviceId, dev) in devices) {
            if (dev.accountId == target) walkBans.getOrPut(deviceId) { LinkedHashSet() }.add(removal)
        }
    }

    // Shared removal projection for RemoveAccount and the owner handover: the account
    // leaves ACTIVE with its role reset (admin-ness is meaningless while removed) and
    // all its devices banned and sealed — a tombstone, never row deletion.
    fun removeAccount(target: AccountId, removal: MessageId) {
        val targetAcc = accounts.getValue(target)
        if (targetAcc.role.isAdmin) removedAdmins[target] = removal
        sealDevicesOf(target, removal)
        accounts[target] =
            targetAcc.copy(role = AccountRole.MEMBER, status = IdentityStatus.BANNED)
        for ((deviceId, dev) in devices) {
            if (dev.accountId == target && dev.status == IdentityStatus.ACTIVE) {
                devices[deviceId] = dev.copy(status = IdentityStatus.BANNED)
            }
        }
    }

    for (id in order) {
        val node = nodes.getValue(id)
        val event = node.event
        if (event == null && !node.unsupported) {
            // Proven forgery (undecodable bytes / wrong payload type): REJECTED,
            // poisoning structural descendants.
            verdicts[id] = VerificationState.REJECTED
            poisoned.add(id)
            continue
        }
        // Reachable and every ancestor VERIFIED, else PENDING.
        if (id !in reachable || ancestors.getValue(id).any { verdicts[it] != VerificationState.VERIFIED }) {
            verdicts[id] = VerificationState.PENDING
            continue
        }
        // Self-certifying ids first: disproven authenticity outranks everything below.
        if (!node.derivationOk) {
            verdicts[id] = VerificationState.REJECTED
            poisoned.add(id)
            continue
        }
        val authorId = node.authorDeviceId
        val shadowAuthor = devices[authorId]
        // Author keys resolve through the author's defining AddDevice node — the
        // shadow keeps decision fields only, never key material.
        val authorKey = shadowAuthor?.let { author ->
            (nodes[author.nodeId]?.event as? GlobalEventPayload.AddDevice)?.signingPublicKey
        } ?: if (genesisKey != null && authorId == genesisKey.deviceId) {
            genesisKey.signingPublicKey
        } else {
            null
        }
        if (authorKey == null) {
            // Unresolvable author → PENDING, never REJECTED.
            verdicts[id] = VerificationState.PENDING
            continue
        }
        val sig = node.authorSignature
        if (sig == null || sig.isEmpty() ||
            !crypto.verifyAuthor(authorKey, node.signingBytes, sig)
        ) {
            verdicts[id] = VerificationState.REJECTED
            poisoned.add(id)
            continue
        }
        // Redundant with the check above (kept for an exact poisoned set).
        if (node.prevIds.any { it in poisoned }) {
            verdicts[id] = VerificationState.PENDING
            poisoned.add(id)
            continue
        }
        // An unreadable node is judged on its readable header and signature first; an authentic one is
        // never folded, and its descendants wait PENDING on it (the ancestor gate above). A null event
        // reaching here is one (forgeries left above).
        if (event == null || node.unsupported) {
            verdicts[id] = VerificationState.UNSUPPORTED
            continue
        }
        // Author liveness is decided by the cut gate below; reaching it means live.
        val authorIsShadow = shadowAuthor != null
        val authorAccountId = shadowAuthor?.accountId

        // A revocation never counts against a concurrent mutual revoker: this node
        // and the seal concurrently revoke each other's principals (device or
        // account, any revocation types — ban, demotion, removal). That paradox
        // belongs to the restart loop, not the seal. Single directed edges
        // (third-party grief), sequential nodes and non-revocations are unaffected.
        fun revokesPrincipal(
            ev: GlobalEventPayload,
            targetDev: PeerId,
            targetAcct: AccountId?,
        ): Boolean = when (ev) {
            is GlobalEventPayload.RemoveDevice -> ev.targetDeviceId == targetDev
            is GlobalEventPayload.RemoveAdmin -> ev.targetAccountId == targetAcct
            is GlobalEventPayload.RemoveAccount ->
                ev.targetAccountId == targetAcct || devices[targetDev]?.accountId == ev.targetAccountId

            else -> false
        }

        fun mutuallyRevoked(seal: MessageId): Boolean {
            if (id in ancestors.getValue(seal) || seal in ancestors.getValue(id)) return false
            val sealNode = nodes[seal] ?: return false
            val sealEvent = sealNode.event ?: return false
            val sealAuthorAcct = devices[sealNode.authorDeviceId]?.accountId ?: return false
            return revokesPrincipal(event, sealNode.authorDeviceId, sealAuthorAcct) &&
                    revokesPrincipal(sealEvent, authorId, authorAccountId)
        }

        fun effectiveAdmin(account: AccountId): Boolean {
            val acc = accounts[account] ?: return false
            if (acc.status != IdentityStatus.ACTIVE) return removedAdmins[account]?.let(::mutuallyRevoked) ?: false
            // OWNER implies admin authority (mirrors the room tier's role check).
            if (acc.role.isAdmin) return true
            // Demoted only by a concurrent mutual revoker → still admin here;
            // settled demotions count.
            return walkDemotions[account].orEmpty().any(::mutuallyRevoked) ||
                    carriedDemotions[account].orEmpty().any(::mutuallyRevoked)
        }

        // Demotion seal: voids admin-gated events before any demotion that sit outside
        // its ancestry. Post-demotion events are positional (re-grants reopen). Only
        // carried demotions can sort after this node.
        fun sealed(account: AccountId): Boolean = carriedDemotions[account].orEmpty().any { seal ->
            positionOf.getValue(id) < positionOf.getValue(seal) &&
                    id !in ancestors.getValue(seal) && !mutuallyRevoked(seal)
        }
        // Author cut: sequential walk bans kill inline (first mover wins); carried
        // bans each seal their ancestry-exterior (the ban itself and its vouched ancestry
        // exempt): every ban counts, or a banned device could vouch for its own forgeries
        // with an earlier-dated ban of itself. Deliberately no mutual-revoker exemption here: liveness outranks
        // authority — acts by a banned author are void, full stop. Concurrent
        // counter-bans still resolve (both void → oscillation → maximal pick keeps
        // mutual destruction); the mutual exemption lives only on the demotion
        // side (effectiveAdmin/sealed), where the position-gated seal can't
        // oscillate on its own. Poisoned/unresolvable nodes never reach here.
        val authorCutInline = walkBans[authorId].orEmpty().any { it in ancestors.getValue(id) }
        // Banning a device of one's own only takes power away, so an account removal never voids it: otherwise
        // a discarded owner device could void its own discarding with an earlier-dated handover.
        val bansOwnDevice = event is GlobalEventPayload.RemoveDevice && authorAccountId != null &&
                devices[event.targetDeviceId]?.accountId == authorAccountId
        val authorCutCarried = carriedBans[authorId].orEmpty().any {
            it != id && id !in ancestors.getValue(it) &&
                    !(bansOwnDevice && nodes[it]?.event is GlobalEventPayload.RemoveAccount)
        }
        // The genesis device introduces itself, so a seal on it would cut the root every other event rests on.
        // It is pinned structurally (genesisKey + id-derivation): it is the trust root's authenticity, and the whole
        // sponsorship chain of an honest handover resolves through it even when the genesis device is banned.
        val isGenesisIntro = event is GlobalEventPayload.AddDevice && genesisKey != null &&
                event.deviceId == genesisKey.deviceId &&
                event.signingPublicKey.contentEquals(genesisKey.signingPublicKey)
        if (!isGenesisIntro && (authorCutInline || authorCutCarried)) {
            // Banned device acting outside the ban's ancestry: void, no shadow effect.
            if (event is GlobalEventPayload.AddDevice && event.deviceId !in devices) {
                ignoredAddDevices.add(event.deviceId)
            }
            verdicts[id] = VerificationState.VERIFIED
            continue
        }
        // A stolen relay must not act as its owner.
        if (shadowAuthor?.deviceType == DeviceType.HEADLESS && !isRelayEvent(event)) {
            if (event is GlobalEventPayload.AddDevice && event.deviceId !in devices) {
                ignoredAddDevices.add(event.deviceId)
            }
            verdicts[id] = VerificationState.VERIFIED
            continue
        }
        when (event) {
            is GlobalEventPayload.AddAccount -> {
                if (id == genesis?.nodeId) {
                    // Genesis: owner by definition (and admin by implication).
                    accounts[event.accountId] = FoldAccount(
                        accountId = event.accountId,
                        accountSigningPublicKey = event.accountSigningPublicKey,
                        role = AccountRole.OWNER,
                        status = IdentityStatus.ACTIVE,
                        nodeId = id,
                    )
                    owner = event.accountId
                    sponsorKeys[authorId to event.accountId] = event.accountSigningPublicKey
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                if (accounts.containsKey(event.accountId)) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                if (genesis != null && genesis.accountId == event.accountId) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                // Sponsored (member-level): fresh authors can't sponsor.
                if (!authorIsShadow) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                accounts[event.accountId] = FoldAccount(
                    accountId = event.accountId,
                    accountSigningPublicKey = event.accountSigningPublicKey,
                    role = AccountRole.MEMBER,
                    status = IdentityStatus.ACTIVE,
                    nodeId = id,
                )
                sponsorKeys[authorId to event.accountId] = event.accountSigningPublicKey
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.AddDevice -> {
                // First valid add wins; tombstoned ids stay dead.
                if (devices.containsKey(event.deviceId)) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                fun ignoreAdd() {
                    ignoredAddDevices.add(event.deviceId)
                    verdicts[id] = VerificationState.VERIFIED
                }

                val target = accounts[event.accountId]
                if (event.keySignature == null) {
                    // Branch 1: own-device add.
                    if (!authorIsShadow || target == null || authorAccountId != event.accountId) {
                        ignoreAdd()
                        continue
                    }
                } else {
                    val binding = event.bindingBytes()
                    // A carried tombstone kills re-entry adds — never the historical intro
                    // of a device that is itself already carried-banned. The ban seal
                    // re-applies to that device regardless (its events outside the ban's
                    // ancestry stay cut, and any replayed ban re-bans it), so the intro is
                    // history, not re-entry — but without the intro the device's authorship
                    // un-resolves mid-loop and the ban can't re-mint, oscillating the
                    // restart into the attacker's fixpoint (the handover + self-ban shape,
                    // for the genesis owner and every successor alike). Fresh device ids
                    // are never carried-banned, so rule 2 still governs re-entry; the
                    // genesis self-intro is covered the same way whenever its device is
                    // carried-banned, and by the structural pin below otherwise.
                    val tombstoneExempt = event.deviceId in carriedBans
                    if (target == null) {
                        // Branch 2: same-signer AddAccount earlier in canonical order.
                        // Tombstoned accounts kill these at every position.
                        val sponsorKey = sponsorKeys[authorId to event.accountId]
                        if ((!tombstoneExempt && event.accountId in carriedTombstonedAccounts) ||
                            sponsorKey == null ||
                            !crypto.verifyBinding(sponsorKey, binding, event.keySignature)
                        ) {
                            ignoreAdd()
                            continue
                        }
                    } else {
                        // Branch 3: account-key-authorized add (recovery relay, genesis intro).
                        if (target.status != IdentityStatus.ACTIVE ||
                            (!tombstoneExempt && !isGenesisIntro &&
                                    event.accountId in carriedTombstonedAccounts) ||
                            !crypto.verifyBinding(
                                target.accountSigningPublicKey,
                                binding,
                                event.keySignature,
                            )
                        ) {
                            ignoreAdd()
                            continue
                        }
                    }
                }
                // Advertised signed prekey: verified against the device signing key from
                // this same event (same layout as provisioning signs). Present-but-invalid
                // fails the add like a bad binding; absent means no E2EE-initiation
                // material for this device yet (sync/requester side must already hold it).
                val spkId = event.signedPreKeyId
                val spkPub = event.signedPreKeyPublicKey
                val spkSig = event.signedPreKeySignature
                if ((spkId == null) != (spkPub == null) || (spkPub == null) != (spkSig == null) ||
                    (spkPub != null && spkSig != null &&
                            !crypto.verifyBinding(event.signingPublicKey, spkPub, spkSig))
                ) {
                    ignoreAdd()
                    continue
                }
                devices[event.deviceId] = FoldDevice(
                    deviceId = event.deviceId,
                    accountId = event.accountId,
                    status = IdentityStatus.ACTIVE,
                    deviceType = event.deviceType,
                    addedBy = authorId,
                    branch1 = event.keySignature == null,
                    nodeId = id,
                    signedPreKeyNodeId = if (spkPub != null) id else null,
                    servicesNodeId = null,
                )
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.SetSignedPreKey -> {
                // The author is the subject. A ban seal already voided it above; here it needs
                // a live shadow device, a key of the same encoding as the device's own encryption
                // key (anything else would fail every peer's X3DH to it), and a valid device-key
                // signature over the new prekey.
                val authorEncryptionKey = shadowAuthor?.let { author ->
                    (nodes[author.nodeId]?.event as? GlobalEventPayload.AddDevice)?.encryptionPublicKey
                }
                if (shadowAuthor == null || shadowAuthor.status != IdentityStatus.ACTIVE ||
                    authorEncryptionKey == null || event.publicKey.size != authorEncryptionKey.size ||
                    !crypto.verifyBinding(authorKey, event.publicKey, event.signature)
                ) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                devices[authorId] = shadowAuthor.copy(signedPreKeyNodeId = id)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.SetDeviceServices -> {
                // The author is the subject, as for SetSignedPreKey. A ban seal already voided it above; here it
                // needs a live shadow device. The list was checked when decoded.
                if (shadowAuthor == null || shadowAuthor.status != IdentityStatus.ACTIVE) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                devices[authorId] = shadowAuthor.copy(servicesNodeId = id)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.UpdateAccountMetadata -> {
                // The subject is the author's own account, named by the node header: no target to
                // smuggle, no seals. A ban seal already voided it above; here the author device and
                // its account must be live and the header must name that account. Ill-formed content
                // stays VERIFIED with no effect (authenticity-only doctrine).
                val subject = node.senderAccountId
                val subjectAcc = accounts[subject]
                if (shadowAuthor == null || shadowAuthor.status != IdentityStatus.ACTIVE ||
                    shadowAuthor.accountId != subject ||
                    subjectAcc == null || subjectAcc.status != IdentityStatus.ACTIVE ||
                    event.entries.hasEntryShapeProblems(allowNullValues = false) ||
                    event.media.hasMediaShapeProblems(allowNullRefs = false)
                ) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                accounts[subject] = subjectAcc.copy(metadataNodeId = id)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.GrantAdmin -> {
                val targetAcc = accounts[event.targetAccountId]
                if (!authorIsShadow || authorAccountId == null || !effectiveAdmin(authorAccountId) ||
                    sealed(authorAccountId) ||
                    targetAcc == null || targetAcc.status != IdentityStatus.ACTIVE ||
                    targetAcc.role != AccountRole.MEMBER
                ) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                accounts[event.targetAccountId] = targetAcc.copy(role = AccountRole.ADMIN)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.RemoveAdmin -> {
                val targetAcc = accounts[event.targetAccountId]
                // The owner is irrevocable: no forgery can strip the network's repair path.
                if (!authorIsShadow || authorAccountId == null ||
                    targetAcc == null || targetAcc.role == AccountRole.OWNER ||
                    event.targetAccountId in formerOwners ||
                    !effectiveAdmin(authorAccountId) ||
                    sealed(authorAccountId)
                ) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                // Like a ban, a demotion seals even when its target is no admin any more (§3).
                walkDemotions.getOrPut(event.targetAccountId) { LinkedHashSet() }.add(id)
                accounts[event.targetAccountId] = targetAcc.copy(role = AccountRole.MEMBER)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.RemoveDevice -> {
                val target = devices[event.targetDeviceId]
                val ownAccount = authorAccountId != null && target != null &&
                        authorAccountId == target.accountId
                // Admins cannot remove the owner's devices (the owner's repair path, §3);
                // the owner removes their own via the own-account branch below.
                val adminPath = authorIsShadow && authorAccountId != null &&
                        effectiveAdmin(authorAccountId) && !sealed(authorAccountId) &&
                        target?.accountId != owner && target?.accountId !in formerOwners
                if (!authorIsShadow || (!adminPath && !ownAccount) || target == null) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                // The ban seals even when its target is already dead: a backdated
                // forgery that pre-kills the target (the owner handover cascade-banning
                // the self-ban's device) must not void the seal — the seal is defined
                // by the ban's own vouching set, not by its effect. (Unknown targets stay
                // pure no-ops: a ban of a never-existent device seals nothing.)
                walkBans.getOrPut(event.targetDeviceId) { LinkedHashSet() }.add(id)
                if (target.status != IdentityStatus.ACTIVE) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                devices[event.targetDeviceId] = target.copy(status = IdentityStatus.BANNED)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.RemoveAccount -> {
                val targetAcc = accounts[event.targetAccountId]
                val ownAccount = authorAccountId != null && authorAccountId == event.targetAccountId
                val adminPath = authorIsShadow && authorAccountId != null &&
                        effectiveAdmin(authorAccountId) && !sealed(authorAccountId)
                if (!authorIsShadow || (!adminPath && !ownAccount) || targetAcc == null) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                val successor = event.successorAccountId
                if (targetAcc.status != IdentityStatus.ACTIVE) {
                    // Nothing left to remove, but it still seals, as a ban of a dead device does.
                    if (successor == null && event.targetAccountId !in formerOwners) {
                        sealDevicesOf(event.targetAccountId, id)
                    }
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                if (successor != null) {
                    // Owner handover: honored only as the owner's own removal carrying a
                    // valid successor — ACTIVE, not the leaver, holding at least one
                    // ACTIVE device at this position that is not a relay (a device-less or
                    // relay-only successor would soft-lock the slot behind an account
                    // that cannot author room content). Any other
                    // RemoveAccount carrying a successor is ignored whole (the field is
                    // owner-only — no smuggling); a failed handover leaves the removal
                    // unhonored too (the owner slot is never empty).
                    val successorAcc = accounts[successor]
                    val successorHasDevice = devices.values.any {
                        it.accountId == successor && it.status == IdentityStatus.ACTIVE &&
                                it.deviceType != DeviceType.HEADLESS
                    }
                    if (!ownAccount || event.targetAccountId != owner ||
                        successor == event.targetAccountId ||
                        successorAcc == null || successorAcc.status != IdentityStatus.ACTIVE ||
                        !successorHasDevice
                    ) {
                        verdicts[id] = VerificationState.VERIFIED
                        continue
                    }
                    accounts[successor] = successorAcc.copy(role = AccountRole.OWNER)
                    owner = successor
                    formerOwners.add(event.targetAccountId)
                    removeAccount(event.targetAccountId, id)
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                // The owner is irrevocable by others, and the owner's own leave without a
                // valid successor is a no-op — the owner slot is never empty.
                if (event.targetAccountId == owner) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                removeAccount(event.targetAccountId, id)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.SetPushTarget -> {
                // Same rules as SetDeviceServices. The latest valid one wins, a clearing one included.
                if (shadowAuthor == null || shadowAuthor.status != IdentityStatus.ACTIVE) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                devices[authorId] = shadowAuthor.copy(pushTargetNodeId = id)
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.SetNetworkPolicySource -> {
                // Admin-gated like GrantAdmin; no target, so nothing else to check but the url's shape.
                if (!authorIsShadow || authorAccountId == null || !effectiveAdmin(authorAccountId) ||
                    sealed(authorAccountId) ||
                    !(event.url.isEmpty() || event.url.startsWith("https://"))
                ) {
                    verdicts[id] = VerificationState.VERIFIED
                    continue
                }
                networkPolicySource = id
                verdicts[id] = VerificationState.VERIFIED
            }

            is GlobalEventPayload.Unknown ->
                error("fold invariant violated: an unknown event must be marked unsupported by the adapter")
        }
    }

    val tombstonedAccounts = accounts.values
        .filter { it.status != IdentityStatus.ACTIVE }
        .map { it.accountId }
        .toSet()
    val shadowBannedDevices = devices.values
        .filter { it.status != IdentityStatus.ACTIVE }
        .map { it.deviceId }
        .toSet()
    // Invalidated adds project as tombstones (never "never-existed" retractions,
    // so pre-ban messages stay verifiable).
    val tombstonedDevices = shadowBannedDevices +
            ignoredAddDevices.filter { it !in devices }
    return ReplayResult(
        output = FoldOutput(
            accounts = accounts.filterValues { it.status == IdentityStatus.ACTIVE },
            devices = devices.filterValues { it.status == IdentityStatus.ACTIVE },
            ownerAccountId = accounts.values
                .firstOrNull { it.status == IdentityStatus.ACTIVE && it.role == AccountRole.OWNER }
                ?.accountId,
            networkPolicySourceNodeId = networkPolicySource,
        ),
        verdicts = verdicts,
        tombstonedAccounts = tombstonedAccounts,
        tombstonedDevices = tombstonedDevices,
        bans = walkBans,
        demotions = walkDemotions,
    )
}
