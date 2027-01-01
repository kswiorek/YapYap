package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.GenesisHash
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which founding event a device holds to (docs/modules/global events.md §3), against roots somebody forged. */
class GenesisPinTest {

    private val harnesses = mutableListOf<ProjectorHarness>()

    private suspend fun TestScope.newHarness(): ProjectorHarness =
        ProjectorHarness.create(this).also { harnesses += it }

    private suspend fun TestScope.network(): ProjectorHarness = newHarness().also {
        it.start()
        runCurrent()
        it.genesis()
        runCurrent()
    }

    @AfterTest
    fun closeHarnesses() {
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    /** A second network in the same room: its root and [size] events on top, far more than the real one has. */
    private suspend fun forgeNetwork(h: ProjectorHarness, size: Int = 30): TestDevice {
        val account = h.newAccount("attacker")
        val device = h.newDevice(account, "attacker-device")
        var tip = h.deliver(device, 1L, addAccountEvent(account), emptyList())
        tip = h.deliver(device, 2L, h.keyedAddEvent(account, device), listOf(tip))
        repeat(size) {
            tip = h.deliver(device, 3L + it, GlobalEventPayload.GrantAdmin(account.accountId), listOf(tip))
        }
        return device
    }

    private suspend fun assertOwnNetwork(h: ProjectorHarness, attacker: TestDevice) {
        assertEquals(h.account.accountId, h.identity.getOwnerAccountId())
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertFalse(h.identity.isAccountOwner(attacker.account.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(h.realRoot()))
    }

    private suspend fun ProjectorHarness.realRoot(): MessageId =
        nodesOf<GlobalEventPayload.AddAccount> { it.accountId == account.accountId }.single().messageId

    /** Puts everything [h] holds into [into]: with its verdicts for the same device updated, else as sync brings it. */
    private suspend fun copy(h: ProjectorHarness, into: ProjectorHarness, keepVerdicts: Boolean = false) {
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            val state = if (keepVerdicts) row.verificationState else VerificationState.PENDING
            into.messageRepo.insert(row.payload, row.isOrphaned, row.ancestryComplete, state)
        }
    }

    /** [sponsor]'s network adds a device of a new account, which has got the intro and nothing else yet. */
    private suspend fun TestScope.newcomerTo(sponsor: ProjectorHarness): ProjectorHarness {
        val (_, device) = sponsor.sponsor("newcomer", at = 11_000L)
        runCurrent()
        val newcomer = newHarness()
        newcomer.become(device)
        newcomer.identity.seedProvisionalPeerAccount(sponsor.account.record, AccountRole.MEMBER, "sponsor")
        newcomer.identity.seedProvisionalPeerDevice(
            sponsor.account.accountId,
            sponsor.oldPhone.deviceType,
            sponsor.oldPhone.record,
            sponsor.oldPhone.torEndpoint,
        )
        newcomer.start()
        runCurrent()
        return newcomer
    }

    /** What a member who saw the newcomer's addition can make of it: one of its own, on a bigger network of its own. */
    private suspend fun forgeAdditionOf(newcomer: ProjectorHarness, sponsor: ProjectorHarness): TestDevice {
        val addition = sponsor.nodesOf<GlobalEventPayload.AddDevice> { it.deviceId != sponsor.oldPhone.deviceId }.single()
        val attacker = forgeNetwork(newcomer)
        val tip = newcomer.nodesOf<GlobalEventPayload.GrantAdmin>().last().messageId
        newcomer.deliver(attacker, 50L, addition.decodeEvent(), listOf(tip))
        // The same under the sponsor's name, which the attacker cannot sign for.
        newcomer.store(newcomer.node(sponsor.oldPhone, 51L, addition.decodeEvent(), listOf(tip), attacker.signingPrivate))
        return attacker
    }

    @Test
    fun forgedGenesis_withMoreEvents_changesNothing() = runTest {
        val h = network()
        val before = h.genesisStore.pinned()

        val attacker = forgeNetwork(h)
        runCurrent()

        assertOwnNetwork(h, attacker)
        assertEquals(before, h.genesisStore.pinned())
    }

    @Test
    fun createdNetwork_isPinnedByTheHashOfItsRoot() = runTest {
        val h = network()

        val root = h.messageRepo.findById(h.rootId())!!.payload
        assertEquals(GenesisHash(h.crypto.sha256(root.signedBytes())), h.genesisStore.pinned())
    }

    @Test
    fun deviceFromBeforePins_holdsToTheNetworkItAccepted() = runTest {
        val h = network()
        val attacker = forgeNetwork(h)
        val tip = h.nodesOf<GlobalEventPayload.GrantAdmin>().last().messageId
        h.deliver(attacker, 50L, h.keyedAddEvent(h.account, h.oldPhone), listOf(tip))
        runCurrent()
        val updated = ProjectorHarness.copyOf(h).also { harnesses += it }
        copy(h, updated, keepVerdicts = true)

        updated.start()
        runCurrent()

        assertOwnNetwork(updated, attacker)
        assertEquals(h.genesisStore.pinned(), updated.genesisStore.pinned())
    }

    @Test
    fun newcomer_followsItsAdditionToTheSponsorsGenesis() = runTest {
        val sponsor = network()
        val newcomer = newcomerTo(sponsor)

        copy(sponsor, newcomer)
        newcomer.refold()
        runCurrent()

        assertEquals(sponsor.account.accountId, newcomer.identity.getOwnerAccountId())
        assertEquals(sponsor.genesisStore.pinned(), newcomer.genesisStore.pinned())
    }

    @Test
    fun newcomer_ignoresAForgedAdditionOfItself() = runTest {
        val sponsor = network()
        val newcomer = newcomerTo(sponsor)

        forgeAdditionOf(newcomer, sponsor)
        runCurrent()
        assertNull(newcomer.genesisStore.pinned())
        assertEquals(setOf(VerificationState.PENDING), newcomer.verdicts().values.toSet())

        copy(sponsor, newcomer)
        newcomer.refold()
        runCurrent()
        assertEquals(sponsor.account.accountId, newcomer.identity.getOwnerAccountId())
        assertEquals(sponsor.genesisStore.pinned(), newcomer.genesisStore.pinned())
    }

    @Test
    fun newcomer_waitsForTheWholeHistoryBehindItsAddition() = runTest {
        val sponsor = network()
        val newcomer = newcomerTo(sponsor)
        // Newest first, as sync walks back from the head the intro names.
        val history = sponsor.messageRepo.findAllInRoom(RoomId.GLOBAL).map { it.payload }.asReversed()

        for (node in history.dropLast(1)) newcomer.store(node)
        runCurrent()
        assertNull(newcomer.genesisStore.pinned())

        newcomer.store(history.last())
        runCurrent()
        assertEquals(sponsor.genesisStore.pinned(), newcomer.genesisStore.pinned())
    }

    @Test
    fun newcomer_whoseAdditionHasTwoParents_waitsForBoth() = runTest {
        val sponsor = network()
        // Two events at once, which the newcomer's addition then both builds on.
        val base = sponsor.frontier()
        val (_, member) = sponsor.sponsor("member", at = 10_500L)
        runCurrent()
        val late = sponsor.deliver(sponsor.oldPhone, 10_600L, GlobalEventPayload.GrantAdmin(member.account.accountId), base)
        runCurrent()
        val newcomer = newcomerTo(sponsor)
        val history = sponsor.messageRepo.findAllInRoom(RoomId.GLOBAL).map { it.payload }

        for (node in history.filter { it.messageId != late }) newcomer.store(node)
        runCurrent()
        assertNull(newcomer.genesisStore.pinned())
        assertNull(newcomer.identity.getOwnerAccountId())

        newcomer.store(history.single { it.messageId == late })
        runCurrent()
        assertEquals(sponsor.verdicts(), newcomer.verdicts())
        assertEquals(sponsor.genesisStore.pinned(), newcomer.genesisStore.pinned())
    }

    @Test
    fun recovery_answeredTwice_followsTheAdditionOfTheDeviceThatAnswered() = runTest {
        val sponsor = network()
        val newcomer = newcomerTo(sponsor)
        // Somebody else's answer came first: an addition by a device the newcomer has not heard of.
        val (_, other) = sponsor.sponsor("other", at = 12_000L)
        runCurrent()
        val addition = sponsor.nodesOf<GlobalEventPayload.AddDevice> { it.accountId != sponsor.account.accountId }
            .first { it.decodeEvent().let { e -> e is GlobalEventPayload.AddDevice && e.deviceId != other.deviceId } }
        newcomer.deliver(other, 12_500L, addition.decodeEvent(), listOf(addition.messageId))

        copy(sponsor, newcomer)
        newcomer.refold()
        runCurrent()

        assertEquals(sponsor.genesisStore.pinned(), newcomer.genesisStore.pinned())
    }

    @Test
    fun forgedDeviceOfTheFounder_doesNotStopTheNetwork() = runTest {
        val h = network()
        val stranger = h.newDevice(h.account, "stranger")
        // Sorts before everything, and introduces itself as the founding device did.
        h.deliver(stranger, 1L, addDeviceEvent(h.account, stranger), emptyList())
        runCurrent()

        val (sponsored, _) = h.sponsor("member", at = 12_000L)
        runCurrent()

        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertNotNull(h.identity.getAccountStatus(sponsored.accountId))
    }
}
