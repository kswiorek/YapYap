package org.yapyap.orchestrator.fold.room

import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Dynamics fuzzer for the room restart loop (§4): drives the real core
 * ([roomFoldToFixpoint]) with synthetic nodes and asserts the picked fixpoint keeps the
 * planted attacker out, the owner slot filled, and honestly-removed accounts removed.
 * No crypto stub exists — the fold reads no oracle, so synthetic rows suffice.
 *
 * Mirrors [org.yapyap.orchestrator.globalevent] `AbstractFoldDynamicsFuzzTest`: `ancestors`
 * are the emitted reference sets (not transitive closures — the dynamics stress, not the
 * seal-definition precision, which [RoomFoldTest] pins with real closures).
 *
 * Worlds are ancestor-closed by construction (every emitted ancestry ⊆ order), so
 * `order` doubles as the fold set per the core contract — there is no separate set.
 * Content and pin rows interleave the order and the scrubbed-equivalence assertion pins
 * their no-op property on every seed; the valid pin set is asserted against the plan.
 */
private fun roomFuzzAccount(i: Int) = AccountId("room-fuzz-acct-$i")

private data class RoomFuzzWorld(
    val order: List<MessageId>,
    val nodes: Map<MessageId, RoomFoldNode>,
    val ancestors: Map<MessageId, Set<MessageId>>,
    val genesis: RoomGenesisInfo,
    /** The planted forger: honestly removed mid-world, forges backdated counter-events. */
    val attacker: AccountId,
    /** Owner after the world's honest ops (handover seeds move it). */
    val expectedOwner: AccountId,
    /** Accounts honestly removed (attacker included): never ACTIVE in the fixpoint. */
    val expectedRemoved: Set<AccountId>,
    /** Never-member account: authors only content, and is targeted only by the planted
     * third-party grant forgery — must never gain a row. */
    val ghost: AccountId,
    /** Content rows (null events) interleaved in [order]: no-ops by construction. */
    val textIds: Set<MessageId>,
    /** Every pin row in [order], valid or not: no-ops for membership by construction. */
    val pinIds: Set<MessageId>,
    /** Pins authored by a then-current owner or admin with full ancestry: must be judged valid. */
    val expectedValidPins: Set<MessageId>,
)

private fun genRoomWorld(seed: Int): RoomFuzzWorld {
    val r = Random(seed)
    val nAccounts = 3 + r.nextInt(3) // 3..5; account 0 = genesis owner.
    val owner0 = roomFuzzAccount(0)

    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, RoomFoldNode>()
    val ancestors = HashMap<MessageId, Set<MessageId>>()
    fun emit(author: AccountId, event: RoomEventPayload?, anc: Set<MessageId>, pin: Boolean = false): MessageId {
        val id = MessageId(Uuid.random())
        order.add(id)
        nodes[id] = RoomFoldNode(
            id = id,
            authorAccountId = author,
            createdAt = Instant.fromEpochMilliseconds(0),
            event = event,
            pin = pin
        )
        ancestors[id] = anc
        return id
    }

    fun frontier(): Set<MessageId> = order.toSet()

    // Genesis: every account an initial member; account 0 owns by definition.
    val genesisId = emit(
        owner0,
        RoomEventPayload.RoomCreated(
            initialMemberIds = (0 until nAccounts).map { roomFuzzAccount(it) },
            roomName = "fuzz-room",
            roomType = RoomType.TEXT_CHANNEL,
            spaceId = null,
        ),
        emptySet(),
    )
    val genesis = RoomGenesisInfo(genesisId)

    // Honest setup: owner grants one admin (never the attacker — picked below).
    val admin = roomFuzzAccount(1 + r.nextInt(nAccounts - 1))
    emit(owner0, RoomEventPayload.AddAdmin(admin), frontier())

    // Planted attacker: a plain member. Never-admin removed members cannot run the
    // mutual attack — their forged admin-gated events are ignored at position.
    val attacker = ((2 until nAccounts).toList() + listOf(1))
        .map { roomFuzzAccount(it) }
        .first { it != admin }
    var expectedOwner = owner0
    var currentAdmin = owner0
    val expectedRemoved = HashSet<AccountId>()

    // ~1/3 of seeds: honest owner handover mid-world; subsequent honest ops come from the
    // new owner. The old owner joins the expected-removed set.
    if (nAccounts >= 4 && r.nextInt(3) == 0) {
        val successor = (0 until nAccounts).map { roomFuzzAccount(it) }
            .first { it != expectedOwner && it != attacker }
        // Half of the handovers go to an honestly removed member: the successor need not be ACTIVE.
        if (r.nextBoolean()) emit(expectedOwner, RoomEventPayload.MemberRemove(successor, null), frontier())
        emit(
            expectedOwner,
            RoomEventPayload.MemberRemove(expectedOwner, successor),
            frontier(),
        )
        expectedRemoved.add(expectedOwner)
        expectedOwner = successor
        currentAdmin = successor
    }

    // Honest removal of the attacker with full ancestry.
    emit(currentAdmin, RoomEventPayload.MemberRemove(attacker, null), frontier())
    expectedRemoved.add(attacker)

    // Honest pins: the current owner and the granted admin pin with full ancestry.
    val pinIds = HashSet<MessageId>()
    val expectedValidPins = HashSet<MessageId>()
    for (pinner in setOf(currentAdmin, admin)) {
        val id = emit(pinner, null, frontier(), pin = true)
        pinIds.add(id)
        expectedValidPins.add(id)
    }

    // Never-member content author: proves stranger content is inert (its author is
    // never read — content rows skip before the author is consulted).
    val ghost = AccountId("room-fuzz-ghost-$seed")

    // Content rows interleaved before the forgeries: null events ride the order as
    // no-ops (needed for closures/positions, never authority). Forgeries below may
    // chain over them — the production shape, where frontier tips are content.
    val textIds = HashSet<MessageId>()
    repeat(1 + r.nextInt(3)) {
        val author = listOf(attacker, ghost, roomFuzzAccount(r.nextInt(nAccounts))).random(r)
        val anc = if (r.nextBoolean()) frontier() else order.shuffled(r).take(r.nextInt(order.size + 1)).toSet()
        textIds.add(emit(author, null, anc))
    }

    // 0..4 forgeries with small stale ancestries (backdated/concurrent).
    val stalePool = order.toList()
    repeat(r.nextInt(5)) {
        val stale = stalePool.shuffled(r).take(r.nextInt(stalePool.size + 1)).toSet()
        when (r.nextInt(100)) {
            // Counter-demotion of the remover by the attacker.
            in 0 until 25 -> emit(attacker, RoomEventPayload.RemoveAdmin(currentAdmin), stale)
            // Counter-removal of the remover by the attacker.
            in 25 until 50 -> emit(attacker, RoomEventPayload.MemberRemove(currentAdmin, null), stale)
            // Third-party grief: removal / demotion / grant by the attacker.
            in 50 until 65 -> {
                val pool = (0 until nAccounts).map { roomFuzzAccount(it) }
                    .filter { it != attacker && it != currentAdmin }
                if (pool.isNotEmpty()) emit(
                    attacker,
                    RoomEventPayload.MemberRemove(pool.random(r), null),
                    stale,
                )
            }

            in 65 until 75 -> emit(
                attacker,
                RoomEventPayload.AddAdmin(roomFuzzAccount(r.nextInt(nAccounts))),
                stale,
            )
            // Malformed handover shapes: non-owner self-leave with a successor, and
            // non-owner removal carrying a successor — both ignored whole.
            in 75 until 90 -> if (r.nextBoolean()) {
                emit(
                    attacker,
                    RoomEventPayload.MemberRemove(
                        attacker,
                        roomFuzzAccount(r.nextInt(nAccounts)),
                    ),
                    stale,
                )
            } else {
                emit(
                    attacker,
                    RoomEventPayload.MemberRemove(currentAdmin, roomFuzzAccount(r.nextInt(nAccounts))),
                    stale,
                )
            }
            // Forged removal/demotion targeting the owner — irrevocable, ignored.
            else -> if (r.nextBoolean()) {
                emit(attacker, RoomEventPayload.MemberRemove(expectedOwner, null), stale)
            } else {
                emit(attacker, RoomEventPayload.RemoveAdmin(expectedOwner), stale)
            }
        }
    }

    // Invalid pins at stale ancestry: the removed attacker (never an admin, so no ancestry
    // can make its pin valid), the never-member ghost, a plain member, and a handed-over
    // old owner pinning after its own removal.
    val plainMembers = (0 until nAccounts).map { roomFuzzAccount(it) }
        .filter { it != owner0 && it != admin && it != attacker && it != expectedOwner }
    val invalidPinners = listOf(attacker, attacker, ghost) + plainMembers +
            (if (expectedOwner != owner0) listOf(owner0) else emptyList())
    repeat(1 + r.nextInt(4)) {
        val pool = order.toList()
        val anc = if (r.nextBoolean()) frontier() else pool.shuffled(r).take(r.nextInt(pool.size + 1)).toSet()
        pinIds.add(emit(invalidPinners.random(r), null, anc, pin = true))
    }

    // Planted third-party grant: the removed attacker adds the never-member ghost.
    // In-order (a VERIFIED ∧ complete row in production terms), but sealed or ignored
    // at position — the ghost must never gain a row. Exclusion now lives in the fold
    // logic, not in a separate set, so the plant is production-reachable.
    val stalePool2 = order.toList()
    emit(
        attacker,
        RoomEventPayload.MemberAdd(ghost),
        stalePool2.shuffled(r).take(r.nextInt(stalePool2.size + 1)).toSet(),
    )

    return RoomFuzzWorld(
        order = order,
        nodes = nodes,
        ancestors = ancestors,
        genesis = genesis,
        attacker = attacker,
        expectedOwner = expectedOwner,
        expectedRemoved = expectedRemoved,
        ghost = ghost,
        textIds = textIds,
        pinIds = pinIds,
        expectedValidPins = expectedValidPins,
    )
}

class RoomFoldDynamicsFuzzTest {
    @Test
    fun attacker_never_member_and_owner_intact_in_picked_fixpoint() {
        val seeds = 20000
        var oscillations = 0
        var maxWalks = 0
        var handovers = 0
        repeat(seeds) { seed ->
            val world = genRoomWorld(seed)
            if (world.expectedOwner != roomFuzzAccount(0)) handovers++
            var walks = 0
            val result = roomFoldToFixpoint(
                order = world.order,
                nodes = world.nodes,
                ancestors = world.ancestors,
                genesis = world.genesis,
                onOscillation = { oscillations++ },
                onWalk = { _, _ -> walks++ },
            )
            if (walks > maxWalks) maxWalks = walks
            // Content-row invariance: the same world with the no-op rows scrubbed
            // (from the order, the nodes, and every reference set) must fold
            // identically — content perturbs neither shadow state nor seals.
            val noOps = world.textIds + world.pinIds
            val scrubbed = roomFoldToFixpoint(
                order = world.order.filter { it !in noOps },
                nodes = world.nodes.filterKeys { it !in noOps },
                ancestors = world.ancestors
                    .filterKeys { it !in noOps }
                    .mapValues { (_, anc) -> anc - noOps },
                genesis = world.genesis,
            )
            assertEquals(scrubbed.output, result.output, "seed $seed: content or pin rows perturbed the members")
            assertEquals(scrubbed.seals, result.seals, "seed $seed: content or pin rows perturbed the seals")
            assertEquals(world.expectedValidPins, result.validPins, "seed $seed: wrong valid pin set")
            val members = result.output.members
            val active = members.filterValues { it.status == RoomMemberStatus.ACTIVE }
            if (world.attacker in active) {
                fail(
                    "seed $seed: attacker ${world.attacker} ACTIVE in picked fixpoint " +
                            "seals=${result.seals}",
                )
            }
            for (removed in world.expectedRemoved) {
                if (removed in active) {
                    fail("seed $seed: honestly-removed $removed ACTIVE in picked fixpoint")
                }
            }
            assertEquals(
                world.expectedOwner,
                result.output.ownerAccountId,
                "seed $seed: owner slot moved (expected ${world.expectedOwner})",
            )
            assertEquals(
                FoldRoomMember(
                    world.expectedOwner,
                    RoomMemberRole.OWNER,
                    RoomMemberStatus.ACTIVE,
                    accessBits = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN),
                ),
                members[world.expectedOwner]?.copy(admission = null),
                "seed $seed: owner row not OWNER/ACTIVE",
            )
            if (world.ghost in members) {
                fail("seed $seed: planted third-party grant gave ${world.ghost} a member row")
            }
        }
        println("room-dynamics-fuzz: $seeds seeds, oscillations=$oscillations maxWalks=$maxWalks handovers=$handovers")
        // No oscillation assertion: unlike the global tier (whose ban-cut half can cycle),
        // room replays converge monotonically once the seals are carried — the restart loop
        // and the maximal-seal ranking stay as the safety net for pathological sets, with
        // the counter reported for the projector's 8.4 oscillation log. Restarts themselves
        // are routine: the honest removal always mints a seal on walk 0, forcing walk 1.
        assertTrue(maxWalks >= 2, "expected the restart loop to run (honest removal mints a seal)")
        assertTrue(handovers > 0, "expected some honest-handover seeds")
    }

    @Test
    fun narrowings_plantedBanAndDefaultBitsNarrowing_survivePrivateConcurrentNoise() {
        val seeds = 3000
        var finalUnbans = 0
        var oscillations = 0
        repeat(seeds) { seed ->
            val world = genAccessWorld(seed)
            if (world.finalUnban) finalUnbans++
            val result = roomFoldToFixpoint(
                order = world.order,
                nodes = world.nodes,
                ancestors = world.ancestors,
                genesis = world.genesis,
                onOscillation = { oscillations++ },
            )
            val members = result.output.members
            val victim = members[world.victim]
            if (world.finalUnban) {
                // An honest unban descending from everything is the only way out of a ban.
                if (victim != null && (victim.status == RoomMemberStatus.BANNED || victim.status == RoomMemberStatus.ACTIVE)) {
                    fail("seed $seed: victim ${victim.status} after a descending unban")
                }
            } else {
                assertEquals(
                    RoomMemberStatus.BANNED,
                    victim?.status,
                    "seed $seed: banned victim not BANNED (narrowing undone by a concurrent widening)",
                )
            }
            val owner = members[world.owner]
            assertEquals(RoomMemberStatus.ACTIVE, owner?.status, "seed $seed: owner not ACTIVE")
            assertEquals(RoomMemberRole.OWNER, owner?.role, "seed $seed: owner lost its role")
            assertTrue(
                AccessBit.PIN !in result.output.settings.defaultBits,
                "seed $seed: PIN narrowing undone by a concurrent widening",
            )

            val again = roomFoldToFixpoint(world.order, world.nodes, world.ancestors, world.genesis)
            assertEquals(result.output, again.output, "seed $seed: fold not deterministic")
            assertEquals(result.seals, again.seals, "seed $seed: seals not deterministic")
            assertEquals(result.narrowings, again.narrowings, "seed $seed: narrowings not deterministic")

            val noOps = world.noOpIds
            val scrubbed = roomFoldToFixpoint(
                order = world.order.filter { it !in noOps },
                nodes = world.nodes.filterKeys { it !in noOps },
                ancestors = world.ancestors.filterKeys { it !in noOps }.mapValues { (_, anc) -> anc - noOps },
                genesis = world.genesis,
            )
            assertEquals(scrubbed.output, result.output, "seed $seed: content or pin rows perturbed the output")
            assertEquals(scrubbed.seals, result.seals, "seed $seed: content or pin rows perturbed the seals")
            assertEquals(
                scrubbed.narrowings,
                result.narrowings,
                "seed $seed: content or pin rows perturbed the narrowings"
            )
        }
        println("room-access-fuzz: $seeds seeds, finalUnbans=$finalUnbans oscillations=$oscillations")
        assertTrue(finalUnbans > 0, "expected some seeds with an honest descending unban")
    }

    @Test
    fun roles_assignmentsAndDeletions_convergeAndAreOrderIndependent() {
        val seeds = 3000
        var assignedSeeds = 0
        var unassignWins = 0
        repeat(seeds) { seed ->
            val world = genRoleWorld(seed)
            val result = roomFoldToFixpoint(
                world.order, world.nodes, world.ancestors, world.genesis, world.defaultRoleId,
            )
            val space = checkNotNull(result.output.space) { "seed $seed: control room has no space state" }
            val active = result.output.members.filterValues { it.status == RoomMemberStatus.ACTIVE }.keys

            for ((account, roles) in space.assignments) {
                assertTrue(account in active, "seed $seed: $account holds roles without being ACTIVE")
                for (role in roles) {
                    assertTrue(role in space.roles, "seed $seed: $account holds the dead role $role")
                    val assigns = world.assignsOf(account, role)
                    assertTrue(
                        assigns.any { assign ->
                            world.unassignsOf(account, role).all { it in world.ancestors.getValue(assign) }
                        },
                        "seed $seed: $account holds $role though every assign is concurrent with an unassign",
                    )
                }
            }
            for (deleted in world.deletedRoles) {
                assertTrue(deleted !in space.roles, "seed $seed: deleted role $deleted is live")
                assertTrue(
                    space.assignments.values.none { deleted in it },
                    "seed $seed: deleted role $deleted assigned"
                )
                assertTrue(deleted !in space.roleMetadata, "seed $seed: deleted role $deleted keeps metadata")
                assertTrue(
                    space.access.keys.none { it.second == deleted },
                    "seed $seed: deleted role $deleted keeps access"
                )
            }
            if (space.assignments.isNotEmpty()) assignedSeeds++
            unassignWins += world.concurrentAssignUnassignPairs

            val again = roomFoldToFixpoint(
                world.order, world.nodes, world.ancestors, world.genesis, world.defaultRoleId,
            )
            assertEquals(result.output, again.output, "seed $seed: fold not deterministic")

            val reordered = roomFoldToFixpoint(
                world.randomTopologicalOrder(Random(seed)),
                world.nodes,
                world.ancestors,
                world.genesis,
                world.defaultRoleId,
            ).output.space
            assertEquals(space.assignments, reordered?.assignments, "seed $seed: assignments depend on the order")
            assertEquals(space.roles.toSet(), reordered?.roles?.toSet(), "seed $seed: live roles depend on the order")
        }
        println("room-role-fuzz: $seeds seeds, assignedSeeds=$assignedSeeds concurrentAssignUnassignPairs=$unassignWins")
        assertTrue(assignedSeeds > 0, "expected some seeds that end with assignments")
        assertTrue(unassignWins > 0, "expected concurrent assign/unassign pairs")
    }
}

private data class AccessFuzzWorld(
    val order: List<MessageId>,
    val nodes: Map<MessageId, RoomFoldNode>,
    val ancestors: Map<MessageId, Set<MessageId>>,
    val genesis: RoomGenesisInfo,
    val owner: AccountId,
    /** Honestly banned by the owner; noise never descends from that ban. */
    val victim: AccountId,
    /** An honest owner unban descending from every node closes the scenario. */
    val finalUnban: Boolean,
    val noOpIds: Set<MessageId>,
)

private fun allBits(vararg bits: AccessBit): Set<AccessBit> = bits.toSet()

/**
 * One world per seed with two planted narrowings by the owner — a ban of the victim and a removal of `PIN`
 * from the default bits — amid noise by several admins whose ancestry never includes the ban, nor the
 * default-bits writes for the `PIN` narrowing's own ancestry, so both are genuine narrowings and no event
 * descending from them can legitimately undo them. Parent sets are random, so noise is concurrent and
 * sorts before or after the planted events.
 */
private fun genAccessWorld(seed: Int): AccessFuzzWorld {
    val r = Random(seed * 7919 + 13)
    val accounts = (0 until 7).map { roomFuzzAccount(it) }
    val owner = accounts[0]
    val admins = listOf(accounts[1], accounts[2])
    val victim = accounts[6]
    val authors = listOf(owner) + admins
    val victimInitiallyMember = r.nextBoolean()

    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, RoomFoldNode>()
    val ancestors = HashMap<MessageId, Set<MessageId>>()
    fun emit(
        author: AccountId,
        event: RoomEventPayload?,
        parents: Collection<MessageId>,
        pin: Boolean = false
    ): MessageId {
        val id = MessageId(Uuid.random())
        val closure = HashSet<MessageId>()
        for (parent in parents) {
            closure.add(parent)
            closure.addAll(ancestors.getValue(parent))
        }
        order.add(id)
        nodes[id] = RoomFoldNode(
            id = id,
            authorAccountId = author,
            createdAt = Instant.fromEpochMilliseconds(0),
            event = event,
            pin = pin
        )
        ancestors[id] = closure
        return id
    }

    val members = accounts.filter { it != victim || victimInitiallyMember }
    val genesisId = emit(
        owner,
        RoomEventPayload.RoomCreated(
            initialMemberIds = members,
            roomName = "access-fuzz",
            roomType = RoomType.TEXT_CHANNEL,
            spaceId = null,
            settings = listOf(
                SettingEntry(
                    SettingKeys.DEFAULT_BITS,
                    AccessBits.of(allBits(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)).toHex()
                ),
            ),
        ),
        emptyList(),
    )
    var setup = genesisId
    for (admin in admins) setup = emit(owner, RoomEventPayload.AddAdmin(admin), listOf(setup))

    val noOps = HashSet<MessageId>()
    val bitsTainted = HashSet<MessageId>()
    val banDescendants = HashSet<MessageId>()
    var banId: MessageId? = null
    var narrowId: MessageId? = null

    fun randomBits(): Set<AccessBit> =
        listOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN).filter { r.nextBoolean() }.toSet()

    fun noiseEvent(): RoomEventPayload {
        val target = accounts.random(r)
        val aboutVictim = if (r.nextInt(3) == 0) victim else target
        return when (r.nextInt(14)) {
            0, 1 -> RoomEventPayload.MemberInvite(aboutVictim)
            2 -> RoomEventPayload.MemberJoin()
            3, 4 -> RoomEventPayload.MemberUnban(aboutVictim)
            5, 6 -> RoomEventPayload.MemberAdd(aboutVictim)
            7 -> RoomEventPayload.MemberRemove(target, null)
            8 -> RoomEventPayload.MemberBan(target)
            9 -> RoomEventPayload.SetAccess(target, AccessBits.of(randomBits()))
            10, 11 -> RoomEventPayload.SettingSet(SettingKeys.DEFAULT_BITS, AccessBits.of(randomBits()).toHex())
            12 -> RoomEventPayload.SettingSet(
                SettingKeys.JOIN_POLICY,
                if (r.nextBoolean()) SettingKeys.JOIN_POLICY_OPEN else SettingKeys.JOIN_POLICY_CLOSED,
            )

            else -> if (r.nextBoolean()) RoomEventPayload.AddAdmin(target) else RoomEventPayload.RemoveAdmin(target)
        }
    }

    fun pickParents(exclude: Set<MessageId>): List<MessageId> {
        val pool = order.filter { it !in exclude && ancestors.getValue(it).none { a -> a in exclude } }
        return listOf(setup) + pool.shuffled(r).take(r.nextInt(5))
    }

    val noiseCount = 6 + r.nextInt(9)
    val banAt = r.nextInt(noiseCount + 1)
    val narrowAt = r.nextInt(noiseCount + 1)
    for (i in 0..noiseCount) {
        if (i == banAt) {
            // The owner's honest ban; it may descend from anything but the PIN narrowing's exclusions do not apply.
            banId = emit(owner, RoomEventPayload.MemberBan(victim), pickParents(emptySet()))
        }
        if (i == narrowAt) {
            // Its ancestry holds no default-bits write, so it saw PIN granted and truly narrows it.
            narrowId = emit(
                owner,
                RoomEventPayload.SettingSet(
                    SettingKeys.DEFAULT_BITS,
                    AccessBits.of(allBits(AccessBit.WRITE, AccessBit.REACT)).toHex(),
                ),
                pickParents(bitsTainted),
            )
        }
        if (i == noiseCount) break
        val excluded = setOfNotNull(banId, narrowId)
        val event = noiseEvent()
        val author = if (event is RoomEventPayload.MemberJoin) accounts.random(r) else authors.random(r)
        val id = emit(author, event, pickParents(excluded))
        if (event is RoomEventPayload.SettingSet && event.key == SettingKeys.DEFAULT_BITS) bitsTainted.add(id)
        if (bitsTainted.any { it in ancestors.getValue(id) }) bitsTainted.add(id)
        if (banId != null && banId in ancestors.getValue(id)) banDescendants.add(id)
    }
    check(banDescendants.isEmpty()) { "noise descended from the planted ban" }

    // Content and pin rows with random ancestry: no-ops by construction.
    repeat(1 + r.nextInt(3)) {
        noOps.add(emit(accounts.random(r), null, pickParents(emptySet())))
    }
    repeat(r.nextInt(3)) {
        noOps.add(emit(accounts.random(r), null, pickParents(emptySet()), pin = true))
    }

    val finalUnban = r.nextInt(3) == 0
    if (finalUnban) emit(owner, RoomEventPayload.MemberUnban(victim), order.toList())

    return AccessFuzzWorld(
        order = order,
        nodes = nodes,
        ancestors = ancestors,
        genesis = RoomGenesisInfo(genesisId),
        owner = owner,
        victim = victim,
        finalUnban = finalUnban,
        noOpIds = noOps,
    )
}

private data class RoleFuzzWorld(
    val order: List<MessageId>,
    val nodes: Map<MessageId, RoomFoldNode>,
    val ancestors: Map<MessageId, Set<MessageId>>,
    val genesis: RoomGenesisInfo,
    val defaultRoleId: RoleId,
    val deletedRoles: Set<RoleId>,
    val concurrentAssignUnassignPairs: Int,
) {
    fun assignsOf(account: AccountId, role: RoleId): List<MessageId> = nodes.values
        .filter { (it.event as? RoomEventPayload.RoleAssign)?.let { e -> e.account == account && e.roleId == role } == true }
        .map { it.id }

    fun unassignsOf(account: AccountId, role: RoleId): List<MessageId> = nodes.values
        .filter { (it.event as? RoomEventPayload.RoleUnassign)?.let { e -> e.account == account && e.roleId == role } == true }
        .map { it.id }

    /** Another canonical order: a random linear extension of the ancestry. */
    fun randomTopologicalOrder(random: Random): List<MessageId> {
        val placed = LinkedHashSet<MessageId>()
        val remaining = order.toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { ancestors.getValue(it).all { ancestor -> ancestor in placed } }
            val next = ready.random(random)
            placed.add(next)
            remaining.remove(next)
        }
        return placed.toList()
    }
}

/**
 * A control room owned by account 0 with an admin and plain members, then role events by the owner and the
 * admin with random ancestry. Every event on a role descends from that role's creation (the author saw it),
 * so the outcome must not depend on how concurrent events are ordered; plain members are removed in noise.
 */
private fun genRoleWorld(seed: Int): RoleFuzzWorld {
    val r = Random(seed * 104729 + 7)
    val accounts = (0 until 5).map { roomFuzzAccount(it) }
    val owner = accounts[0]
    val admin = accounts[1]
    val plain = accounts.drop(2)
    val authors = listOf(owner, admin)
    val spaceId = SpaceId(RoomId(Uuid.random()))
    val defaultRole = RoleId(Uuid.random())

    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, RoomFoldNode>()
    val ancestors = HashMap<MessageId, Set<MessageId>>()
    fun emit(author: AccountId, event: RoomEventPayload, parents: Collection<MessageId>): MessageId {
        val id = MessageId(Uuid.random())
        val closure = HashSet<MessageId>()
        for (parent in parents) {
            closure.add(parent)
            closure.addAll(ancestors.getValue(parent))
        }
        order.add(id)
        nodes[id] = RoomFoldNode(
            id = id,
            authorAccountId = author,
            createdAt = Instant.fromEpochMilliseconds(0),
            event = event,
            pin = false
        )
        ancestors[id] = closure
        return id
    }

    val genesisId = emit(
        owner,
        RoomEventPayload.RoomCreated(listOf(owner), "role-fuzz", RoomType.SPACE_CONTROL, spaceId),
        emptyList(),
    )
    var setup = genesisId
    for (account in accounts.drop(1)) {
        setup = emit(owner, RoomEventPayload.MemberInvite(account), listOf(setup))
        setup = emit(account, RoomEventPayload.MemberJoin(), listOf(setup))
    }
    setup = emit(owner, RoomEventPayload.AddAdmin(admin), listOf(setup))

    fun randomParents(): List<MessageId> = listOf(setup) + order.shuffled(r).take(r.nextInt(6))

    val roles = List(3) { RoleId(Uuid.random()) }
    val created = HashMap<RoleId, MessageId>()
    for (role in roles) {
        created[role] = emit(
            authors.random(r),
            RoomEventPayload.RoleCreated(role, listOf(MetadataEntry("name", "role-$seed"))),
            randomParents(),
        )
    }
    val room = RoomId(Uuid.random())
    val deleted = HashSet<RoleId>()
    repeat(8 + r.nextInt(14)) {
        val role = roles.random(r)
        val parents = randomParents() + created.getValue(role)
        val target = plain.random(r)
        val author = authors.random(r)
        when (r.nextInt(10)) {
            0, 1, 2, 3 -> emit(author, RoomEventPayload.RoleAssign(target, role), parents)
            4, 5 -> emit(author, RoomEventPayload.RoleUnassign(target, role), parents)
            6 -> emit(
                author,
                RoomEventPayload.RoleMetadataSet(role, listOf(MetadataEntry("name", "n${r.nextInt(3)}"))),
                parents
            )

            7 -> emit(
                author,
                RoomEventPayload.SpaceRoomAccessSet(room, role, AccessBits.of(setOf(AccessBit.READ, AccessBit.WRITE))),
                parents,
            )

            8 -> if (r.nextInt(3) == 0) {
                deleted.add(role)
                emit(author, RoomEventPayload.RoleDeleted(role), parents)
            }

            else -> emit(owner, RoomEventPayload.MemberRemove(target, null), parents)
        }
    }

    var pairs = 0
    val assigns = nodes.values.filter { it.event is RoomEventPayload.RoleAssign }
    val unassigns = nodes.values.filter { it.event is RoomEventPayload.RoleUnassign }
    for (assign in assigns) {
        val a = assign.event as RoomEventPayload.RoleAssign
        for (unassign in unassigns) {
            val u = unassign.event as RoomEventPayload.RoleUnassign
            val concurrent =
                assign.id !in ancestors.getValue(unassign.id) && unassign.id !in ancestors.getValue(assign.id)
            if (concurrent && a.account == u.account && a.roleId == u.roleId) pairs++
        }
    }
    return RoleFuzzWorld(order, nodes, ancestors, RoomGenesisInfo(genesisId), defaultRole, deleted, pairs)
}
