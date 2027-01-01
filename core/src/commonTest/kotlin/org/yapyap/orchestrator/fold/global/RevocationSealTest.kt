package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a removed or demoted principal signs afterwards, dated before its revocation, has no effect. */
class RevocationSealTest {
    private lateinit var h: ProjectorHarness

    private fun network(body: suspend TestScope.() -> Unit) = runTest {
        h = ProjectorHarness.create(this)
        h.start()
        runCurrent()
        h.genesis()
        runCurrent()
        body()
    }

    @AfterTest
    fun close() = h.close()

    private suspend fun TestScope.sponsor(name: String, admin: Boolean): Pair<TestAccount, TestDevice> =
        h.sponsor(name, grantAdmin = admin, at = h.clock.now().epochSeconds + 1).also { runCurrent() }

    /** [author]'s event dated [at] on top of [parent], by default right below the root, as a forger would place it. */
    private suspend fun TestScope.backdate(
        author: TestDevice,
        at: Long,
        event: GlobalEventPayload,
        parent: MessageId? = null,
    ): MessageId = h.deliver(author, at, event, listOf(parent ?: h.rootId())).also { runCurrent() }

    private suspend fun TestScope.ownerPublishes(publish: suspend GlobalEventProjector.() -> Unit) {
        h.become(h.oldPhone)
        h.tickTo(13_000)
        h.projector.publish()
        runCurrent()
    }

    /** What every device publishes now and then, so that the account has written something the removal saw. */
    private suspend fun TestScope.rotatePreKey(device: TestDevice): MessageId {
        val spk = h.rotatedSpk(device)
        return h.deliver(device, 11_500, GlobalEventPayload.SetSignedPreKey(spk.publicKey.bytes, spk.signature))
            .also { runCurrent() }
    }

    private suspend fun isAdmin(account: TestAccount) = h.identity.isAccountAdmin(account.accountId)
    private suspend fun status(account: TestAccount) = h.identity.getAccountStatus(account.accountId)
    private suspend fun status(device: TestDevice) = h.identity.getDeviceStatus(device.deviceId)

    @Test
    fun removeAccount_voidsTheRemovedAdminsBackdatedGrant() = network {
        val (admin, device) = sponsor("admin", admin = true)
        val (puppet, _) = sponsor("puppet", admin = false)
        rotatePreKey(device)
        ownerPublishes { publishRemoveAccount(admin.accountId) }

        backdate(device, 12_000, GlobalEventPayload.GrantAdmin(puppet.accountId))

        assertFalse(isAdmin(puppet))
        assertEquals(IdentityStatus.BANNED, status(admin))
    }

    @Test
    fun removeAccount_keepsWhatItSaw() = network {
        val (admin, device) = sponsor("admin", admin = true)
        val (friend, _) = sponsor("friend", admin = false)
        val rotation = rotatePreKey(device)
        h.deliver(device, 11_600, GlobalEventPayload.GrantAdmin(friend.accountId))
        runCurrent()

        ownerPublishes { publishRemoveAccount(admin.accountId) }

        assertTrue(isAdmin(friend))
        assertEquals(IdentityStatus.ACTIVE, status(friend))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(rotation))
    }

    @Test
    fun removeAccount_removedAccountCannotAddADeviceLater() = network {
        val (admin, device) = sponsor("admin", admin = true)
        rotatePreKey(device)
        ownerPublishes { publishRemoveAccount(admin.accountId) }
        val later = h.newDevice(admin, "later")
        val backdated = h.newDevice(admin, "backdated")

        h.deliver(device, 14_000, addDeviceEvent(admin, later))
        backdate(device, 12_000, addDeviceEvent(admin, backdated))

        assertEquals(IdentityStatus.BANNED, status(admin))
        assertFalse(status(later) == IdentityStatus.ACTIVE)
        assertFalse(status(backdated) == IdentityStatus.ACTIVE)
        assertTrue(h.verdicts().values.all { it == VerificationState.VERIFIED })
    }

    @Test
    fun removeAccount_isNotReplacedByTheAccountsOwnBackdatedRemoval() = network {
        val (admin, device) = sponsor("admin", admin = true)
        val (puppet, _) = sponsor("puppet", admin = false)
        val seen = h.frontier().single()
        ownerPublishes { publishRemoveAccount(admin.accountId) }

        val grant = backdate(device, 12_000, GlobalEventPayload.GrantAdmin(puppet.accountId), seen)
        backdate(device, 12_001, GlobalEventPayload.RemoveAccount(admin.accountId, null), grant)

        assertFalse(isAdmin(puppet))
        assertEquals(IdentityStatus.BANNED, status(admin))
    }

    @Test
    fun removeDevice_isNotReplacedByTheDevicesOwnBackdatedRemoval() = network {
        val (_, device) = sponsor("admin", admin = true)
        val (puppet, _) = sponsor("puppet", admin = false)
        val seen = h.frontier().single()
        ownerPublishes { publishRemoveDevice(device.deviceId) }

        val grant = backdate(device, 12_000, GlobalEventPayload.GrantAdmin(puppet.accountId), seen)
        backdate(device, 12_001, GlobalEventPayload.RemoveDevice(device.deviceId), grant)

        assertFalse(isAdmin(puppet))
        assertEquals(IdentityStatus.BANNED, status(device))
    }

    @Test
    fun removeAdmin_isNotReplacedByTheAdminsOwnBackdatedDemotion() = network {
        val (admin, device) = sponsor("admin", admin = true)
        val (puppet, _) = sponsor("puppet", admin = false)
        val seen = h.frontier().single()
        ownerPublishes { publishRemoveAdmin(admin.accountId) }

        val grant = backdate(device, 12_000, GlobalEventPayload.GrantAdmin(puppet.accountId), seen)
        backdate(device, 12_001, GlobalEventPayload.RemoveAdmin(admin.accountId), grant)

        assertFalse(isAdmin(puppet))
        assertFalse(isAdmin(admin))
    }

    @Test
    fun removeAdmin_ofAReappointedAdmin_sealsAgain() = network {
        val (admin, device) = sponsor("admin", admin = true)
        val (puppet, _) = sponsor("puppet", admin = false)
        ownerPublishes { publishRemoveAdmin(admin.accountId) }
        ownerPublishes { publishGrantAdmin(admin.accountId) }
        val seen = h.frontier().single()
        h.tickTo(15_000)
        h.projector.publishRemoveAdmin(admin.accountId)
        runCurrent()

        backdate(device, 14_000, GlobalEventPayload.GrantAdmin(puppet.accountId), seen)

        assertFalse(isAdmin(puppet))
    }

    @Test
    fun removeDevice_answeredWithABackdatedRemovalOfTheRemover_removesBoth() = network {
        val (_, stolen) = sponsor("stolen", admin = true)
        val (remover, device) = sponsor("remover", admin = true)
        h.become(device)
        h.tickTo(13_000)
        h.projector.publishRemoveDevice(stolen.deviceId)
        runCurrent()

        backdate(stolen, 12_000, GlobalEventPayload.RemoveAccount(remover.accountId, null))

        assertEquals(IdentityStatus.BANNED, status(stolen))
        assertEquals(IdentityStatus.BANNED, status(remover))
    }

    @Test
    fun handover_isNotUndoneByAnAdminsBackdatedRemovalOfTheFormerOwner() = network {
        val (successor, _) = sponsor("successor", admin = false)
        val (_, attacker) = sponsor("attacker", admin = true)
        val seen = h.frontier().single()
        ownerPublishes { publishRemoveAccount(h.account.accountId, successor.accountId) }

        backdate(attacker, 13_001, GlobalEventPayload.RemoveAccount(h.account.accountId, null), seen)
        backdate(attacker, 13_002, GlobalEventPayload.RemoveDevice(h.oldPhone.deviceId), seen)
        backdate(attacker, 13_003, GlobalEventPayload.RemoveAccount(successor.accountId, null), seen)

        assertTrue(h.identity.isAccountOwner(successor.accountId))
        assertEquals(IdentityStatus.BANNED, status(h.account))
    }
}
