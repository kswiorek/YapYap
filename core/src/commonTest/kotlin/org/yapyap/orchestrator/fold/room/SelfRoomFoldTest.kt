package org.yapyap.orchestrator.fold.room

import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.RoomFlag
import org.yapyap.protocol.envelopes.SettingKeys
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private val Me = AccountId("self-me")
private val Stranger = AccountId("self-stranger")
private val Room = RoomId(Uuid.random())

private fun selfRoom(): RoomWorld = RoomWorld().also { it.emit(Me, RoomEventPayload.SelfRoomCreated(), emptyList()) }

private fun hidden(on: Boolean, room: RoomId = Room) = AccountSetting.RoomFlagSet(RoomFlag.HIDDEN, room, on)
private fun cooldown(days: Int) = AccountSetting.FriendRequestCooldown(days)

private fun set(
    world: RoomWorld,
    vararg settings: AccountSetting,
    initial: Boolean = false,
    parents: Collection<MessageId> = world.frontier(),
    author: AccountId = Me,
): MessageId = world.emit(author, RoomEventPayload.AccountSettingsSet(settings.toList(), initial), parents)

private fun settingsOf(result: RoomReplayResult): Set<AccountSetting> = checkNotNull(result.output.accountSettings).toSet()

class SelfRoomFoldTest {

    @Test
    fun genesis_twoRoots_seatTheAccountAloneWithEveryBit() {
        val w = selfRoom()
        w.emit(Me, RoomEventPayload.SelfRoomCreated(), emptyList())

        val output = w.fold().output

        assertEquals(RoomType.SELF, output.roomType)
        val member = output.members.values.single()
        assertEquals(Me, member.accountId)
        assertEquals(RoomMemberRole.MEMBER, member.role)
        assertEquals(RoomMemberStatus.ACTIVE, member.status)
        assertEquals(setOf(AccessBit.READ) + AccessBit.GRANTABLE, member.accessBits)
        assertEquals(emptyList(), output.accountSettings)
        assertNull(output.relation)
    }

    @Test
    fun event_withoutEffectInASelfRoom_changesNothing() {
        val events = listOf(
            RoomEventPayload.MemberAdd(Stranger),
            RoomEventPayload.MemberRemove(Me, null),
            RoomEventPayload.MemberBan(Me),
            RoomEventPayload.AddAdmin(Me),
            RoomEventPayload.MemberJoin(),
            RoomEventPayload.SetAccess(Me, AccessBits.of(emptySet())),
            RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE),
            RoomEventPayload.RelationSet(RelationValue.FRIEND),
        )
        for (event in events) {
            val w = selfRoom()
            set(w, cooldown(3))
            val before = w.fold().output
            w.emit(Me, event)

            assertEquals(before, w.fold().output, event::class.simpleName)
        }
    }

    @Test
    fun accountSettingsSet_byAnotherAccount_changesNothing() {
        val w = selfRoom()
        set(w, cooldown(3), author = Stranger)

        assertEquals(emptySet(), settingsOf(w.fold()))
    }

    @Test
    fun accountSettingsSet_inAnOrdinaryRoom_changesNothing() {
        val w = RoomWorld().also { it.genesis(Me, listOf(Me)) }
        val before = w.fold().output
        set(w, cooldown(3))

        assertEquals(before, w.fold().output)
        assertNull(before.accountSettings)
    }

    @Test
    fun accountSettingsSet_sameKeyAgain_lastWriteWins() {
        val w = selfRoom()
        set(w, hidden(true), cooldown(3))
        set(w, cooldown(5))
        assertEquals(setOf(hidden(true), cooldown(5)), settingsOf(w.fold()))

        set(w, hidden(false))
        assertEquals(setOf<AccountSetting>(cooldown(5)), settingsOf(w.fold()))
    }

    @Test
    fun accountSettingsSet_concurrentWrites_laterInCanonicalOrderWins() {
        val w = selfRoom()
        val base = w.frontier()
        val first = set(w, cooldown(1), parents = base)
        val second = set(w, cooldown(2), parents = base)

        val (emitted, swapped) = w.foldBothOrders(first, second)

        assertEquals(setOf<AccountSetting>(cooldown(2)), settingsOf(emitted.second))
        assertEquals(setOf<AccountSetting>(cooldown(1)), settingsOf(swapped.second))
    }

    @Test
    fun initialSetting_afterAnyWriteOfItsKey_isIgnored() {
        val w = selfRoom()
        set(w, hidden(true), cooldown(3))
        set(w, hidden(false))
        set(w, hidden(true), cooldown(9), initial = true)

        assertEquals(setOf<AccountSetting>(cooldown(3)), settingsOf(w.fold()))
    }

    @Test
    fun initialSetting_concurrentWithANormalOne_losesInBothOrders() {
        val w = selfRoom()
        val base = w.frontier()
        val normal = set(w, cooldown(3), parents = base)
        val initial = set(w, cooldown(9), initial = true, parents = base)

        for ((label, result) in w.foldBothOrders(normal, initial)) {
            assertEquals(setOf<AccountSetting>(cooldown(3)), settingsOf(result), label)
        }
    }

    @Test
    fun initialSettings_ofTwoDevices_addUpAndTheFirstWinsAKey() {
        val w = selfRoom()
        val other = RoomId(Uuid.random())
        val base = w.frontier()
        set(w, hidden(true), cooldown(3), initial = true, parents = base)
        set(w, hidden(true, other), cooldown(9), initial = true, parents = base)

        assertEquals(setOf(hidden(true), hidden(true, other), cooldown(3)), settingsOf(w.fold()))
    }

    @Test
    fun unknownSetting_isIgnoredBesideKnownOnes() {
        val w = selfRoom()
        set(w, AccountSetting.Unknown(0x55, byteArrayOf(1)), cooldown(3))

        assertEquals(setOf<AccountSetting>(cooldown(3)), settingsOf(w.fold()))
    }

    /** Random writes by several devices, in random canonical orders, against the rule stated the other way round. */
    @Test
    fun fold_randomWrites_eachKeyIsItsLastNormalWriteElseItsFirstInitialOne() {
        val seeds = 2000
        var initialSeeds = 0
        repeat(seeds) { seed ->
            val r = Random(seed)
            val rooms = List(3) { RoomId(Uuid.random()) }
            val w = selfRoom()
            if (r.nextBoolean()) w.emit(Me, RoomEventPayload.SelfRoomCreated(), emptyList())
            repeat(3 + r.nextInt(12)) {
                val parents = w.order.filter { r.nextInt(3) == 0 }.ifEmpty { listOf(w.genesisId) }
                val settings = listOf(hidden(r.nextBoolean(), rooms.random(r)), cooldown(r.nextInt(50)))
                    .shuffled(r).take(1 + r.nextInt(2))
                set(w, *settings.toTypedArray(), initial = r.nextInt(3) == 0, parents = parents)
            }
            val order = w.randomTopologicalOrder(r)

            val writes = order.mapNotNull { w.nodes.getValue(it).event as? RoomEventPayload.AccountSettingsSet }
                .flatMap { event -> event.settings.map { event.initial to it } }
                .groupBy { (_, setting) -> setting.key }
            val expected = writes.values.map { ofKey ->
                val normal = ofKey.lastOrNull { (initial, _) -> !initial }
                if (normal == null) initialSeeds++
                (normal ?: ofKey.first()).second
            }.filter { it.isSet }.toSet()

            assertEquals(expected, settingsOf(w.fold(order = order)), "seed $seed")
        }
        assertTrue(initialSeeds > 0, "expected keys that only initial entries set")
    }
}
