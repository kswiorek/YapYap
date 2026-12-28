package org.yapyap.orchestrator.space

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.room.RoomFoldNode
import org.yapyap.orchestrator.fold.room.RoomFoldOutput
import org.yapyap.orchestrator.fold.room.RoomGenesisInfo
import org.yapyap.orchestrator.fold.room.roomFoldToFixpoint
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.SpaceCatalog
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
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.RecordingRoomEventProjector
import org.yapyap.testfixtures.RoomWrite
import org.yapyap.testfixtures.RoomWriteKind
import org.yapyap.testfixtures.epochSeconds
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val SEEDS = 300
private const val QUIESCENCE_ROUNDS = 40
private const val WRITES_PER_ACTION = 6
private const val BASE_WRITES = 20
private const val DELIVERY_PROBABILITY = 0.25

private val ACCOUNTS = (0..4).map { AccountId("sim-account-$it") }
private val SPACE_OWNER = ACCOUNTS.first()

private val ACCESS_CHOICES = listOf(
    emptySet(),
    setOf(AccessBit.READ),
    setOf(AccessBit.READ, AccessBit.WRITE),
    setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT),
    setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN),
)

private class SimNode(
    val id: MessageId,
    val seq: Int,
    val roomId: RoomId,
    val author: AccountId,
    val event: RoomEventPayload,
    val prevIds: List<MessageId>,
)

/**
 * One deterministic world (docs/history/spaces/plan-C.md C1.10): every account runs a device holding its own copy of the
 * control DAG and of each room DAG, with its own [DefaultSpaceReconciler] over that copy. Random admin and member
 * actions hit the control room, deliveries are random, and a device's reconcile pass may crash before writing. After
 * full delivery the devices reconcile until two rounds write nothing; then every linked room must match the desired
 * state of the shared control state. Rounds are [OrchestratorConfig.reconcileGrace] apart on the devices' clock.
 */
private class Simulation(private val seed: Int) {
    private val random = Random(seed)
    private val ids = Random(seed)
    private val controlId = RoomId(newUuid())
    private val spaceId = SpaceId(controlId)
    private val roomIds = listOf(RoomId(newUuid()), RoomId(newUuid()))
    private val allRooms = listOf(controlId) + roomIds
    private var role = RoleId(newUuid())

    /** Custom roles the actions create, assign and delete; an action on a role not live yet is ignored by the fold. */
    private val customRoles = listOf(RoleId(newUuid()), RoleId(newUuid()))

    private val nodes = HashMap<MessageId, SimNode>()
    private val genesisOf = HashMap<RoomId, MessageId>()
    private val held: Map<AccountId, Map<RoomId, MutableSet<MessageId>>> =
        ACCOUNTS.associateWith { allRooms.associateWith { mutableSetOf() } }
    private val foldCache = HashMap<Pair<RoomId, Set<MessageId>>, RoomFoldOutput>()
    private val clock = FakeClock()
    private val config = MutableStateFlow(OrchestratorConfig())
    private val crypto = DefaultCryptoProvider()
    private val devices = ACCOUNTS.associateWith { Device(it) }
    private var seq = 0
    private var round = 0
    private var totalWrites = 0
    private val log = ArrayList<String>()

    private fun newUuid() = Uuid.fromLongs(ids.nextLong(), ids.nextLong())

    private suspend fun create() {
        role = SpaceIds.defaultRoleId(crypto, spaceId)
        for (room in allRooms) {
            val created = if (room == controlId) {
                RoomEventPayload.RoomCreated(listOf(SPACE_OWNER), "space", RoomType.SPACE_CONTROL, spaceId = null)
            } else {
                RoomEventPayload.RoomCreated(listOf(SPACE_OWNER), "room", RoomType.TEXT_CHANNEL, spaceId)
            }
            val id = newNode(room, SPACE_OWNER, created, emptyList())
            genesisOf[room] = id
            for (account in ACCOUNTS) held.getValue(account).getValue(room) += id
        }
        for (room in roomIds) {
            bootstrap(RoomEventPayload.SpaceRoomLink(room, RoomType.TEXT_CHANNEL))
            val bits = if (room == roomIds.first()) setOf(AccessBit.READ, AccessBit.WRITE) else setOf(AccessBit.READ)
            bootstrap(RoomEventPayload.SpaceRoomAccessSet(room, role, AccessBits.of(bits)))
        }
    }

    private fun bootstrap(event: RoomEventPayload) {
        val id = append(controlId, SPACE_OWNER, event)
        for (account in ACCOUNTS) deliver(account, controlId, id)
    }

    /** Runs the world; returns null when every property held, else a description that reproduces the failure. */
    suspend fun run(): String? {
        create()
        val actions = 15 + random.nextInt(30)
        repeat(actions) {
            controlAction()
            deliverRandomly()
            if (random.nextInt(2) == 0) chaosPass()
        }
        var quietRounds = 0
        var rounds = 0
        while (quietRounds < 2 && rounds < QUIESCENCE_ROUNDS) {
            rounds++
            deliverAll()
            nextRound()
            val before = totalWrites
            for (account in ACCOUNTS.shuffled(random)) reconcile(account, crash = false)
            quietRounds = if (totalWrites == before) quietRounds + 1 else 0
        }
        if (quietRounds < 2) return failure("no quiescence after $QUIESCENCE_ROUNDS rounds (correction loop)")
        val bound = BASE_WRITES + WRITES_PER_ACTION * actions
        if (totalWrites > bound) return failure("$totalWrites room writes for $actions actions exceed the bound $bound")
        return oracle()
    }

    private fun failure(what: String): String =
        "seed $seed: $what (rounds=$round, writes=$totalWrites)\nactions:\n" + log.joinToString("\n") { "  $it" }

    // ------------------------------------------------------------------
    // The oracle
    // ------------------------------------------------------------------

    private fun oracle(): String? {
        val device = SPACE_OWNER
        val control = controlView(device)
        val views = roomViews(device)
        val linked = SpaceDesiredState.linkedRooms(control, views)
        if (linked.map { it.roomId }
                .toSet() != roomIds.toSet()) return failure("a room lost its link: ${linked.map { it.roomId }}")
        for (view in linked) {
            val desired = SpaceDesiredState.desiredRoom(control, view.room)
            for (account in ACCOUNTS) {
                val want = desired.members[account]
                val row = view.members[account]
                val controlStatus = control.members[account]?.status
                val label =
                    "room ${roomIds.indexOf(view.roomId)} account ${ACCOUNTS.indexOf(account)} (control $controlStatus, room ${row?.status}/${row?.role}, want $want)"
                if (want == null) {
                    if (row != null && row.status != RoomMemberStatus.REMOVED) return failure("not out: $label")
                    continue
                }
                if (row?.status != want.status) return failure("status differs: $label")
                if (want.status == RoomMemberStatus.ACTIVE && (row.role != RoomMemberRole.MEMBER) != want.admin) {
                    return failure("admin flag differs: $label")
                }
                if (want.status == RoomMemberStatus.ACTIVE && !want.admin && row.extraBits != want.extraBits) {
                    return failure("extra bits differ: $label")
                }
                if (controlStatus != RoomMemberStatus.ACTIVE && controlStatus != RoomMemberStatus.INVITED &&
                    row.status == RoomMemberStatus.ACTIVE
                ) {
                    return failure("account outside the space is ACTIVE: $label")
                }
            }
            val settings = view.room.settings
            if (settings.defaultBits != desired.defaultBits) {
                return failure(
                    "default bits ${settings.defaultBits} want ${desired.defaultBits} in room ${
                        roomIds.indexOf(
                            view.roomId
                        )
                    }"
                )
            }
            if (settings.joinPolicy != desired.joinPolicy) return failure("join policy ${settings.joinPolicy} want ${desired.joinPolicy}")
            if (settings.archived != desired.archived) return failure("archived ${settings.archived} want ${desired.archived}")
        }
        return null
    }

    // ------------------------------------------------------------------
    // Random actions and deliveries
    // ------------------------------------------------------------------

    private suspend fun controlAction() {
        val target = ACCOUNTS[1 + random.nextInt(ACCOUNTS.size - 1)]
        val room = roomIds.random(random)
        val open = random.nextBoolean()
        val (author, event) = when (random.nextInt(125)) {
            in 0..24 -> adminActor() to RoomEventPayload.MemberInvite(target)
            in 25..29 -> adminActor() to RoomEventPayload.MemberAdd(target)
            in 30..44 -> joiner() to RoomEventPayload.MemberJoin()
            in 45..52 -> leaver().let { it to RoomEventPayload.MemberRemove(it, null) }
            in 53..60 -> adminActor() to RoomEventPayload.MemberRemove(target, null)
            in 61..68 -> adminActor() to RoomEventPayload.MemberBan(target)
            in 69..74 -> adminActor() to RoomEventPayload.MemberUnban(target)
            in 75..82 -> adminActor() to RoomEventPayload.AddAdmin(target)
            in 83..86 -> adminActor() to RoomEventPayload.RemoveAdmin(target)
            in 87..92 -> adminActor() to RoomEventPayload.SpaceRoomAccessSet(
                room,
                (listOf(role) + customRoles).random(random),
                AccessBits.of(ACCESS_CHOICES.random(random)),
            )

            in 93..95 -> adminActor() to RoomEventPayload.SettingSet(
                SettingKeys.JOIN_POLICY,
                if (open) SettingKeys.JOIN_POLICY_OPEN else SettingKeys.JOIN_POLICY_CLOSED,
            )

            in 96..98 -> adminActor() to RoomEventPayload.SpaceRoomSettingSet(
                room,
                SettingKeys.ARCHIVED,
                if (open) SettingKeys.ARCHIVED_TRUE else null,
            )

            in 99..99 -> adminActor() to RoomEventPayload.SettingSet(
                SettingKeys.ARCHIVED,
                if (open) SettingKeys.ARCHIVED_TRUE else null
            )

            in 100..106 -> adminActor() to RoomEventPayload.RoleCreated(customRoles.random(random), emptyList())
            in 107..115 -> adminActor() to RoomEventPayload.RoleAssign(target, customRoles.random(random))
            in 116..120 -> adminActor() to RoomEventPayload.RoleUnassign(target, customRoles.random(random))
            else -> adminActor() to RoomEventPayload.RoleDeleted(customRoles.random(random))
        }
        append(controlId, author, event)
        log += "${ACCOUNTS.indexOf(author)}: ${describe(event)}"
        // The writer's own room writes may crash: its next pass is skipped half the time.
        if (random.nextInt(2) == 0) reconcile(author, crash = random.nextInt(100) < 30)
    }

    /** Mostly an account that its own view shows as invited (or open to anyone), else any non-owner. */
    private fun joiner(): AccountId {
        val invited = ACCOUNTS.drop(1).filter { controlView(it).members[it]?.status == RoomMemberStatus.INVITED }
        return if (invited.isNotEmpty() && random.nextInt(10) < 8) invited.random(random) else ACCOUNTS.drop(1)
            .random(random)
    }

    private fun leaver(): AccountId {
        val active = ACCOUNTS.drop(1).filter { controlView(it).members[it]?.status == RoomMemberStatus.ACTIVE }
        return if (active.isNotEmpty() && random.nextInt(10) < 8) active.random(random) else ACCOUNTS.drop(1)
            .random(random)
    }

    /** Mostly an account that is an admin in its own view, sometimes anybody (the fold ignores the forged event). */
    private fun adminActor(): AccountId {
        if (random.nextInt(10) < 3) return ACCOUNTS.random(random)
        val candidate = ACCOUNTS.random(random)
        val row = controlView(candidate).members[candidate]
        return if (row?.status == RoomMemberStatus.ACTIVE && row.role != RoomMemberRole.MEMBER) candidate else SPACE_OWNER
    }

    private fun describe(event: RoomEventPayload): String = event.toString().replace("sim-account-", "a")

    private fun nextRound() {
        round++
        clock.advanceBy(config.value.reconcileGrace)
    }

    private suspend fun chaosPass() {
        nextRound()
        for (account in ACCOUNTS.shuffled(random)) {
            if (random.nextInt(2) == 0) reconcile(account, crash = random.nextInt(100) < 30)
        }
    }

    private fun deliverRandomly() {
        for (account in ACCOUNTS) {
            for (room in allRooms) {
                val have = held.getValue(account).getValue(room)
                for (node in nodes.values.filter { it.roomId == room && it.id !in have }.sortedBy { it.seq }) {
                    if (random.nextDouble() < DELIVERY_PROBABILITY) deliver(account, room, node.id)
                }
            }
        }
    }

    private fun deliverAll() {
        for (account in ACCOUNTS) for (room in allRooms) {
            for (node in nodes.values.filter { it.roomId == room }.sortedBy { it.seq }) deliver(account, room, node.id)
        }
    }

    /** Hands [id] to the device with its missing ancestry first: a device's copy is always ancestor-closed. */
    private fun deliver(account: AccountId, room: RoomId, id: MessageId) {
        val have = held.getValue(account).getValue(room)
        if (id in have) return
        for (parent in nodes.getValue(id).prevIds) deliver(account, room, parent)
        have += id
    }

    // ------------------------------------------------------------------
    // The DAGs and their folds
    // ------------------------------------------------------------------

    private fun newNode(room: RoomId, author: AccountId, event: RoomEventPayload, prevIds: List<MessageId>): MessageId {
        val id = MessageId(newUuid())
        nodes[id] = SimNode(id, seq++, room, author, event, prevIds)
        return id
    }

    private fun frontier(account: AccountId, room: RoomId): List<MessageId> {
        val have = held.getValue(account).getValue(room)
        val referenced = have.flatMapTo(HashSet()) { nodes.getValue(it).prevIds }
        return have.filter { it !in referenced }.sortedBy { nodes.getValue(it).seq }
    }

    /** Appends a node authored on [author]'s device: its parents are that device's frontier. */
    private fun append(room: RoomId, author: AccountId, event: RoomEventPayload): MessageId {
        val id = newNode(room, author, event, frontier(author, room))
        held.getValue(author).getValue(room) += id
        return id
    }

    private fun fold(room: RoomId, ids: Set<MessageId>): RoomFoldOutput =
        foldCache.getOrPut(room to ids.toSet()) {
            val order = canonicalOrder(ids)
            val ancestors = HashMap<MessageId, Set<MessageId>>()
            for (id in order) {
                val closure = HashSet<MessageId>()
                for (parent in nodes.getValue(id).prevIds) {
                    closure += parent
                    closure += ancestors.getValue(parent)
                }
                ancestors[id] = closure
            }
            roomFoldToFixpoint(
                order = order,
                nodes = order.associateWith { id ->
                    val node = nodes.getValue(id)
                    RoomFoldNode(id, node.author, Instant.fromEpochMilliseconds(0), node.event, pin = false)
                },
                ancestors = ancestors,
                genesis = RoomGenesisInfo(genesisOf.getValue(room)),
                defaultRoleId = if (room == controlId) role else null,
            ).output
        }

    /** A topological order, ties broken by creation sequence: the same set gives the same order on every device. */
    private fun canonicalOrder(ids: Set<MessageId>): List<MessageId> {
        val pending = ids.toMutableSet()
        val order = ArrayList<MessageId>()
        val done = HashSet<MessageId>()
        while (pending.isNotEmpty()) {
            val next = pending.filter { id -> nodes.getValue(id).prevIds.all { it in done } }
                .minByOrNull { nodes.getValue(it).seq } ?: error("held set is not ancestor-closed")
            pending -= next
            done += next
            order += next
        }
        return order
    }

    private fun membersOf(output: RoomFoldOutput): Map<AccountId, RoomMember> =
        output.members.values.associate {
            it.accountId to RoomMember(
                it.accountId,
                it.role,
                it.status,
                it.removalNodeId,
                it.accessBits,
                it.cause,
                it.extraBits
            )
        }

    private fun controlView(account: AccountId): ControlView {
        val output = fold(controlId, held.getValue(account).getValue(controlId))
        val space = checkNotNull(output.space)
        return ControlView(
            spaceId = spaceId,
            defaultRoleId = role,
            members = membersOf(output),
            settings = output.settings,
            catalog = SpaceCatalog(
                space.links, space.access, space.roomArchived, space.formerOwners, space.roles, space.assignments,
            ),
        )
    }

    private fun roomViews(account: AccountId): List<RoomView> = roomIds.map { room ->
        val output = fold(room, held.getValue(account).getValue(room))
        RoomView(Room(room, spaceId, checkNotNull(output.roomType), "room", output.settings), membersOf(output))
    }

    // ------------------------------------------------------------------
    // The devices
    // ------------------------------------------------------------------

    private suspend fun reconcile(account: AccountId, crash: Boolean) {
        if (!crash) devices.getValue(account).reconcile()
    }

    /** [account]'s device: the stores its reconciler reads, filled from the nodes it holds, and what it writes. */
    private inner class Device(private val account: AccountId) {
        private val rooms = FakeRoomRepository()
        private val spaces = FakeSpaceRepository()
        private val messages = FakeMessageRepository()
        private val projector = RecordingRoomEventProjector()
        private val identities = FakeIdentities(PeerId("device-of-${account.id}"), account)
        private val reconciler = DefaultSpaceReconciler(
            roomEventProjector = projector,
            roomRepository = rooms,
            spaceRepository = spaces,
            offerInbox = DefaultSpaceOfferInbox(spaces, rooms, InMemoryIdentityStore(), identities, config, clock),
            messageRepository = messages,
            joins = SpaceJoins(rooms, messages),
            localIdentity = identities,
            views = SpaceViewReader(rooms, spaces, crypto),
            orchestratorConfig = config,
            roomChanges = projector.stateChanges,
            clock = clock,
        )

        init {
            projector.afterPublish = { write ->
                val parents = if (write.kind == RoomWriteKind.MEMBER_JOIN) {
                    ((write.detail as Pair<*, *>).first as List<*>).filterIsInstance<MessageId>()
                } else {
                    frontier(account, write.roomId)
                }
                val id = newNode(write.roomId, account, eventOf(write), parents)
                held.getValue(account).getValue(write.roomId) += id
                store(nodes.getValue(id))
                totalWrites++
            }
        }

        suspend fun reconcile() {
            sync()
            reconciler.reconcile(spaceId)
        }

        /** Commits what this device's folds and log hold now, as its projectors would have. */
        private suspend fun sync() {
            for (room in allRooms) {
                val have = held.getValue(account).getValue(room)
                for (node in have.map { nodes.getValue(it) }.sortedBy { it.seq }) store(node)
                val output = fold(room, have)
                rooms.commitFold(
                    roomId = room,
                    name = "room",
                    type = checkNotNull(output.roomType),
                    spaceId = spaceId.takeIf { room != controlId },
                    settings = output.settings,
                    members = membersOf(output).values,
                    boundaries = emptyMap(),
                )
            }
            spaces.replaceCatalog(spaceId, controlView(account).catalog)
        }

        private suspend fun store(node: SimNode) {
            messages.insert(
                DagPayload.RoomEvent(
                    messageId = node.id,
                    roomId = node.roomId,
                    senderAccountId = node.author,
                    authorDeviceId = PeerId("device-of-${node.author.id}"),
                    prevIds = node.prevIds,
                    createdAt = epochSeconds(node.seq.toLong()),
                    eventBytes = node.event.encode(),
                ),
                isOrphaned = false,
                ancestryComplete = true,
                verificationState = VerificationState.VERIFIED,
            )
        }

        private fun eventOf(write: RoomWrite): RoomEventPayload {
            val target = write.target
            val cause = write.cause
            return when (write.kind) {
                RoomWriteKind.MEMBER_ADD -> RoomEventPayload.MemberAdd(checkNotNull(target), cause)
                RoomWriteKind.MEMBER_INVITE -> RoomEventPayload.MemberInvite(checkNotNull(target), cause)
                RoomWriteKind.MEMBER_REMOVE ->
                    RoomEventPayload.MemberRemove(checkNotNull(target), write.detail as AccountId?, cause)

                RoomWriteKind.MEMBER_BAN -> RoomEventPayload.MemberBan(checkNotNull(target), cause)
                RoomWriteKind.MEMBER_UNBAN -> RoomEventPayload.MemberUnban(checkNotNull(target), cause)
                RoomWriteKind.ADD_ADMIN -> RoomEventPayload.AddAdmin(checkNotNull(target), cause)
                RoomWriteKind.REMOVE_ADMIN -> RoomEventPayload.RemoveAdmin(checkNotNull(target), cause)
                RoomWriteKind.SET_ACCESS -> RoomEventPayload.SetAccess(
                    checkNotNull(target),
                    AccessBits.of((write.detail as Set<*>).filterIsInstance<AccessBit>().toSet()),
                    cause,
                )

                RoomWriteKind.SETTING -> {
                    val setting = write.detail as SettingEntry
                    RoomEventPayload.SettingSet(setting.key, setting.value, cause)
                }

                RoomWriteKind.MEMBER_JOIN -> RoomEventPayload.MemberJoin()
                else -> error("the reconciler writes no ${write.kind}")
            }
        }
    }
}

class SpaceConvergenceTest {

    @Test
    fun reconcile_randomActionsDeliveriesAndCrashes_everyRoomMatchesTheDesiredState() = runTest(timeout = 5.minutes) {
        val failures = (0 until SEEDS).mapNotNull { Simulation(it).run() }

        assertTrue(
            failures.isEmpty(),
            "${failures.size} of $SEEDS seeds failed; first:\n${failures.take(3).joinToString("\n\n")}"
        )
    }
}
