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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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

    /** A device that holds what [h] holds and has not folded it yet. */
    private suspend fun copyOf(h: ProjectorHarness, into: ProjectorHarness) {
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            into.messageRepo.insert(row.payload, row.isOrphaned, row.ancestryComplete, VerificationState.PENDING)
        }
    }

    @Test
    fun forgedGenesis_withMoreEvents_changesNothing() = runTest {
        val h = network()
        val before = h.projector.genesisHash()

        val attacker = forgeNetwork(h)
        runCurrent()

        assertOwnNetwork(h, attacker)
        assertNotNull(before)
        assertEquals(before, h.projector.genesisHash())
    }

    @Test
    fun genesisHash_ofACreatedNetwork_isTheHashOfItsRoot() = runTest {
        val h = network()

        val root = h.messageRepo.findById(h.rootId())!!.payload
        assertEquals(GenesisHash(h.crypto.sha256(root.signedBytes())), h.projector.genesisHash())
    }

    @Test
    fun deviceFromBeforePins_pinsInItsFirstFold() = runTest {
        val h = network()
        // The reboot carries the log and no pin, as a store of an earlier version does.
        val upgraded = h.reboot().also { harnesses += it }
        runCurrent()
        assertEquals(h.projector.genesisHash(), upgraded.projector.genesisHash())

        val attacker = forgeNetwork(upgraded)
        runCurrent()

        assertOwnNetwork(upgraded, attacker)
    }

    @Test
    fun newcomer_followsTheIntroOverABiggerForgedNetwork() = runTest {
        val sponsor = network()
        val attacker = forgeNetwork(sponsor)
        runCurrent()
        val newcomer = newHarness()
        val account = newcomer.newAccount("newcomer")
        newcomer.become(newcomer.newDevice(account, "newcomer-device"))
        newcomer.start()
        runCurrent()

        newcomer.projector.pinGenesis(assertNotNull(sponsor.projector.genesisHash()))
        copyOf(sponsor, newcomer)
        newcomer.refold()
        runCurrent()

        assertEquals(sponsor.account.accountId, newcomer.identity.getOwnerAccountId())
        assertFalse(newcomer.identity.isAccountOwner(attacker.account.accountId))
    }

    @Test
    fun newcomer_withoutThePinnedGenesis_acceptsNothing() = runTest {
        val newcomer = newHarness()
        val account = newcomer.newAccount("newcomer")
        newcomer.become(newcomer.newDevice(account, "newcomer-device"))
        newcomer.start()
        runCurrent()
        newcomer.projector.pinGenesis(GenesisHash(ByteArray(32) { 7 }))

        forgeNetwork(newcomer, size = 2)
        runCurrent()

        assertEquals(setOf(VerificationState.PENDING), newcomer.verdicts().values.toSet())
    }

    @Test
    fun pinGenesis_beforeConfirmation_isReplacedByTheNextIntro() = runTest {
        val h = newHarness()
        h.start()
        runCurrent()

        h.projector.pinGenesis(GenesisHash(ByteArray(32) { 1 }))
        h.projector.pinGenesis(GenesisHash(ByteArray(32) { 2 }))

        assertEquals(GenesisHash(ByteArray(32) { 2 }), h.projector.genesisHash())
    }

    @Test
    fun pinGenesis_onAConfirmedDevice_isIgnored() = runTest {
        val h = newHarness()
        h.identity.insertLocalAccount(h.account.record, AccountRole.OWNER, provisional = true)
        h.identity.insertLocalDevice(h.account.accountId, h.oldPhone.record, provisional = true)
        h.start()
        runCurrent()
        h.genesis()
        runCurrent()
        val own = h.projector.genesisHash()

        h.projector.pinGenesis(GenesisHash(ByteArray(32) { 7 }))

        assertEquals(own, h.projector.genesisHash())
    }

    @Test
    fun createNetwork_afterAnAbandonedOnboarding_holdsToTheNewNetwork() = runTest {
        val h = newHarness()
        h.start()
        runCurrent()
        val abandoned = GenesisHash(ByteArray(32) { 7 })
        h.projector.pinGenesis(abandoned)

        h.genesis()
        runCurrent()

        assertNotEquals(abandoned, h.projector.genesisHash())
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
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
