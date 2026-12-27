package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.SignedPreKeyStatus
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.TestIdentityStack
import org.yapyap.testfixtures.epochSeconds
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultGlobalEventProjectorTest {

    private val harnesses = mutableListOf<ProjectorHarness>()

    private suspend fun TestScope.newHarness(): ProjectorHarness =
        ProjectorHarness.create(this).also { harnesses += it }

    /** A started projector over a network just created. */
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

    private fun tampered(spk: SignedPreKey) = SignedPreKey(
        id = spk.id,
        deviceId = spk.deviceId,
        publicKey = spk.publicKey,
        signature = spk.signature.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() },
    )

    /** The old phone's own rows with a signed prekey, as provisioning leaves them before the genesis. */
    private suspend fun seedLocalIdentity(h: ProjectorHarness): SignedPreKey {
        val spk = h.spk(h.oldPhone)
        h.identity.insertLocalAccount(h.account.record, AccountRole.OWNER, provisional = false)
        val device = h.oldPhone.record.copy(signedPreKey = spk)
        h.identity.insertLocalDevice(h.account.accountId, device, provisional = false)
        return spk
    }

    private suspend fun publishMetadata(
        h: ProjectorHarness,
        entries: List<MetadataEntry>,
        media: List<MediaEntry> = emptyList(),
        at: Long = 11_000L,
    ) {
        h.become(h.oldPhone)
        h.tickTo(at)
        h.projector.publishUpdateAccountMetadata(entries, media)
    }

    @Test
    fun genesis_publish_bootstraps_network() = runTest {
        val h = network()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountAdmin(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertEquals(h.account.accountId, h.identity.getOwnerAccountId())
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(listOf(h.account.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
        assertContains(h.seen, IdentityStateChange.AccountAdded(h.account.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(h.account.accountId))
        // The owner arrives with the network: no handover, no OwnerTransferred.
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
        assertContains(h.seen, IdentityStateChange.DeviceAdded(h.account.accountId, h.oldPhone.deviceId))
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            assertEquals(VerificationState.VERIFIED, row.verificationState)
        }
    }

    @Test
    fun deviceAddedAt_isTheTimeOfItsAddDevice() = runTest {
        val h = newHarness()
        h.start()
        runCurrent()
        assertNull(h.projector.deviceAddedAt(h.oldPhone.deviceId))

        h.genesis()
        runCurrent()

        val added = h.nodesOf<GlobalEventPayload.AddDevice>().single()
        assertEquals(added.createdAt, h.projector.deviceAddedAt(h.oldPhone.deviceId))
    }

    @Test
    fun publish_unconfirmedDevice_isRefusedAndAppendsNothing() = runTest {
        val h = newHarness()
        h.start()
        runCurrent()

        val newcomerAccount = h.newAccount("newcomer")
        val newcomer = h.newDevice(newcomerAccount, "newcomer-device")
        assertFailsWith<DagException.LocalDeviceUnconfirmed> {
            h.projector.publishSponsoredNewAccount(h.invite(newcomer, newcomerAccount), grantAdmin = false)
        }

        assertTrue(h.messageRepo.findAllInRoom(RoomId.GLOBAL).isEmpty())
        assertTrue(h.router.sent.isEmpty())
    }

    @Test
    fun sponsored_new_account_with_grant() = runTest {
        val h = network()

        val (newcomerAccount, newcomer) = h.sponsor("newcomer", grantAdmin = true, at = 11_000L)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(newcomerAccount.accountId))
        assertTrue(h.identity.isAccountAdmin(newcomerAccount.accountId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(newcomer.deviceId))
        assertContains(h.seen, IdentityStateChange.AccountAdded(newcomerAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(newcomerAccount.accountId))
        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(newcomerAccount.accountId, newcomer.deviceId),
        )
    }

    @Test
    fun sponsored_new_account_advertised_spk_enables_e2ee() = runTest {
        val h = network()

        lateinit var spk: SignedPreKey
        val (newcomerAccount, newcomer) = h.sponsor(
            "newcomer",
            signedPreKey = { h.spk(it).also { made -> spk = made } },
            at = 11_000L,
        )
        runCurrent()

        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(newcomerAccount.accountId, newcomer.deviceId),
        )
        val stored = h.identity.getActiveSignedPreKeyForDevice(newcomer.deviceId)
        assertNotNull(stored)
        assertEquals(spk.id, stored.id)
        assertEquals(spk.publicKey, stored.publicKey)
        val resolver = TestIdentityStack(h.crypto, h.identity, InMemoryKeyStore())
        val remote = resolver.resolvePeerPreKeyBundle(newcomer.deviceId)
        assertEquals(EncryptionPublicKey(newcomer.encryptionPublic), remote.identityKey)
        assertEquals(spk.publicKey, remote.signedPreKey.publicKey)
        assertEquals(spk.id, remote.signedPreKey.id)
    }

    @Test
    fun sponsored_new_account_with_tampered_spk_is_ignored() = runTest {
        val h = network()

        val (newcomerAccount, newcomer) = h.sponsor("newcomer", signedPreKey = { tampered(h.spk(it)) }, at = 11_000L)
        runCurrent()

        // The account half still lands (valid AddAccount); only the device add is ignored.
        assertContains(h.seen, IdentityStateChange.AccountAdded(newcomerAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.DeviceAdded && it.deviceId == newcomer.deviceId })
        assertNull(h.identity.getDeviceStatus(newcomer.deviceId))
        assertNull(h.identity.getActiveSignedPreKeyForDevice(newcomer.deviceId))
    }

    @Test
    fun rotation_ban_keeps_synced_siblings() = runTest {
        val h = network()

        val pc = h.addOwnDevice("pc", at = 11_000L)
        val newPhone = h.addOwnDevice("new-phone", at = 12_000L)
        runCurrent()

        assertEquals(
            listOf(pc.deviceId, newPhone.deviceId).sortedBy { it.id },
            h.projector.activeDevicesAddedBy(h.oldPhone.deviceId),
        )

        h.become(newPhone)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(pc.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(newPhone.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(h.oldPhone.deviceId))
        assertEquals(listOf(h.account.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
        assertEquals(
            listOf(pc.deviceId, newPhone.deviceId).sortedBy { it.id },
            h.projector.activeDevicesAddedBy(h.oldPhone.deviceId),
        )
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            assertEquals(VerificationState.VERIFIED, row.verificationState, "node ${row.payload.messageId}")
        }
    }

    @Test
    fun post_ban_backdated_add_is_cut() = runTest {
        val h = network()
        val root = h.rootId()

        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val evil = h.newDevice(h.account, "evil")
        val forged = h.deliver(h.oldPhone, 10_500L, addDeviceEvent(h.account, evil), listOf(root))
        runCurrent()

        // Cut adds are ignored (authentic, stored VERIFIED) and project as tombstones.
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertNull(h.identity.getDeviceIdentity(evil.deviceId))
        assertTrue(h.seen.none { it is IdentityStateChange.DeviceAdded && it.deviceId == evil.deviceId })
    }

    @Test
    fun backdated_add_cascade_through_intermediate() = runTest {
        val h = network()
        val root = h.rootId()

        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val evil = h.newDevice(h.account, "evil")
        val evilAdd = h.deliver(h.oldPhone, 10_500L, addDeviceEvent(h.account, evil), listOf(root))
        val puppet = h.newDevice(h.account, "puppet")
        val puppetAdd = h.deliver(evil, 10_600L, addDeviceEvent(h.account, puppet), listOf(root))
        runCurrent()

        // The cut puppet never enters shadow state, so its own add has an unresolvable
        // author — transitivity via PENDING, not via rejection.
        assertEquals(VerificationState.VERIFIED, h.verdictOf(evilAdd))
        assertEquals(VerificationState.PENDING, h.verdictOf(puppetAdd))
        assertNull(h.identity.getDeviceIdentity(evil.deviceId))
        assertNull(h.identity.getDeviceIdentity(puppet.deviceId))
    }

    @Test
    fun concurrent_with_ban_add_is_cut() = runTest {
        val h = network()
        val beforeBan = h.frontier()

        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        // Created after the ban but chained off the pre-ban frontier: unsynced at ban time, so it
        // sorts after the ban without descending from it, and only the ban's seal can cut it.
        val late = h.newDevice(h.account, "late")
        val lateAdd = h.deliver(h.oldPhone, 13_500L, addDeviceEvent(h.account, late), beforeBan)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(lateAdd))
        assertNull(h.identity.getDeviceIdentity(late.deviceId))
    }

    @Test
    fun self_removal_cuts_backdated_add() = runTest {
        val h = network()
        val root = h.rootId()

        val pc = h.addOwnDevice("pc", at = 11_000L)
        runCurrent()

        // Discarded-phone flow: the old phone signs itself out; a later thief backdates an add.
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val evil = h.newDevice(h.account, "evil")
        val forged = h.deliver(h.oldPhone, 10_500L, addDeviceEvent(h.account, evil), listOf(root))
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertNull(h.identity.getDeviceIdentity(evil.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(pc.deviceId))
    }

    @Test
    fun duplicate_remove_first_in_canonical_order_defines_cut() = runTest {
        val h = network()
        val root = h.rootId()

        val pc = h.addOwnDevice("pc", at = 11_000L)
        val tablet = h.newDevice(h.account, "tablet")
        h.deliver(pc, 11_500L, addDeviceEvent(h.account, tablet))
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(tablet.deviceId))

        // Minimal-ancestry ban sorts first: it defines the cut even though the tablet's add
        // sits inside the later full-frontier ban's ancestry.
        val ban1 = h.deliver(h.oldPhone, 11_800L, GlobalEventPayload.RemoveDevice(pc.deviceId), listOf(root))
        h.tickTo(12_000L)
        h.projector.publishRemoveDevice(pc.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(pc.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(ban1))
        val tabletAddId = h.nodesOf<GlobalEventPayload.AddDevice> { it.deviceId == tablet.deviceId }.first().messageId
        assertEquals(VerificationState.VERIFIED, h.verdictOf(tabletAddId))
        // The tablet committed ACTIVE before the ban landed, then reversed into the tombstone.
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(tablet.deviceId))
        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(h.account.accountId, tablet.deviceId),
        )
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(tablet.deviceId))
    }

    @Test
    fun parked_orphan_at_ban_time_is_cut_and_flips_on_closure() = runTest {
        val h = network()
        val pc = h.addOwnDevice("pc", at = 11_000L)
        runCurrent()

        // The add references a parent the banner never synced: parked outside the frontier.
        val tablet = h.newDevice(h.account, "tablet")
        val parent = h.node(pc, 12_400L, addDeviceEvent(h.account, tablet))
        val parked = h.newDevice(h.account, "parked")
        val parkedAdd = h.node(h.oldPhone, 12_500L, addDeviceEvent(h.account, parked), listOf(parent.messageId))
        h.store(parkedAdd, orphaned = true)

        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        // Provisional while the gap is open: no tombstone, no retraction.
        assertEquals(VerificationState.PENDING, h.verdictOf(parkedAdd.messageId))
        assertNull(h.identity.getDeviceStatus(parked.deviceId))

        // The gap closes on a valid parent. The add now sorts before the ban, where its author was
        // still live, but the ban never vouched for it: judged, and cut.
        h.store(parent)
        h.messageRepo.updateOrphanedFlag(parkedAdd.messageId, isOrphaned = false)
        h.messageRepo.updateAncestryComplete(parkedAdd.messageId, complete = true)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(parent.messageId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(tablet.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(parkedAdd.messageId))
        assertNull(h.identity.getDeviceStatus(parked.deviceId))
        assertTrue(h.seen.none { it is IdentityStateChange.DeviceAdded && it.deviceId == parked.deviceId })
    }

    @Test
    fun cascade_ban_kills_survivor_second_remove_is_noop() = runTest {
        val h = network()

        // Puppet synced pre-ban: survives the ban (accepted residual), stays visible.
        val puppet = h.newDevice(h.account, "puppet")
        h.deliver(h.oldPhone, 11_000L, addDeviceEvent(h.account, puppet))
        val newPhone = h.addOwnDevice("new-phone", at = 12_000L)
        h.become(newPhone)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(puppet.deviceId))
        assertContains(h.projector.activeDevicesAddedBy(h.oldPhone.deviceId), puppet.deviceId)

        // Cascade: killing the survivor requires its own RemoveDevice.
        h.tickTo(14_000L)
        h.projector.publishRemoveDevice(puppet.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(puppet.deviceId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(puppet.deviceId))

        // A second RemoveDevice for the already-banned phone changes nothing.
        val seenCount = h.seen.size
        h.tickTo(15_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(seenCount, h.seen.size)
    }

    @Test
    fun forged_root_is_denied_admin() = runTest {
        val h = network()

        // Second root for a fresh account: unreachable from the winning root, so it and
        // its private branch stay PENDING — never folded, never admin. Honest post-forgery
        // events chaining off the full frontier (both roots) still fold normally.
        val attackerAccount = h.newAccount("attacker-net")
        val forgedRoot = h.deliver(h.oldPhone, 10_500L, addAccountEvent(attackerAccount), emptyList())
        runCurrent()

        assertEquals(VerificationState.PENDING, h.verdictOf(forgedRoot))
        assertNull(h.identity.getAccountStatus(attackerAccount.accountId))
        assertFalse(h.identity.isAccountAdmin(attackerAccount.accountId))
        assertTrue(h.identity.isAccountAdmin(h.account.accountId))
    }

    @Test
    fun forged_same_account_root_is_preempted() = runTest {
        val h = network()

        // Same-account root with a forged earliest timestamp sorts first, but it is
        // unreachable from the winning root — generic PENDING, and the true root preempts
        // the duplicate regardless.
        val forgedRoot = h.deliver(h.oldPhone, 1L, addAccountEvent(h.account), emptyList())
        runCurrent()

        assertEquals(VerificationState.PENDING, h.verdictOf(forgedRoot))
        assertTrue(h.identity.isAccountAdmin(h.account.accountId))
        assertEquals("genesis-user", h.identity.getAccountIdentity(h.account.accountId)?.displayName)
    }

    @Test
    fun device_id_derivation_mismatch_is_rejected() = runTest {
        val h = network()

        // Attacker keys for a victim device_id: the derivation assertion kills the hijack.
        val attackerKeys = h.crypto.generateSigningKeyPair()
        val victimId = PeerId("victim-device-id")
        val hijack = h.deliver(
            h.oldPhone,
            11_000L,
            GlobalEventPayload.AddDevice(
                accountId = h.account.accountId,
                deviceId = victimId,
                signingPublicKey = attackerKeys.publicKey.bytes,
                encryptionPublicKey = h.crypto.generateEncryptionKeyPair().publicKey.bytes,
                torEndpoint = TorEndpoint("hijack.onion"),
                deviceType = DeviceType.DESKTOP,
                keySignature = null,
            ),
        )
        runCurrent()

        assertEquals(VerificationState.REJECTED, h.verdictOf(hijack))
        assertNull(h.identity.getDeviceIdentity(victimId))
    }

    @Test
    fun non_admin_grant_is_ignored() = runTest {
        val h = network()
        val (_, plainDevice) = h.sponsor("plain", at = 11_000L)
        val (otherAccount, _) = h.sponsor("other", at = 11_500L)
        runCurrent()

        val grant = h.deliver(plainDevice, 12_000L, GlobalEventPayload.GrantAdmin(otherAccount.accountId))
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(grant))
        assertFalse(h.identity.isAccountAdmin(otherAccount.accountId))
    }

    @Test
    fun branch1_add_to_other_account_is_ignored() = runTest {
        val h = network()

        val (otherAccount, _) = h.sponsor("other", at = 11_000L)
        runCurrent()

        val intruder = h.newDevice(h.account, "intruder")
        val crossAdd = h.deliver(h.oldPhone, 12_000L, addDeviceEvent(otherAccount, intruder))
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(crossAdd))
        assertNull(h.identity.getDeviceIdentity(intruder.deviceId))
    }

    @Test
    fun tombstoned_author_post_removal_event_is_ignored() = runTest {
        val h = network()
        val (plainAccount, _) = h.sponsor("plain", at = 11_000L)

        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val lateGrant = h.deliver(h.oldPhone, 13_500L, GlobalEventPayload.GrantAdmin(plainAccount.accountId))
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(lateGrant))
        assertFalse(h.identity.isAccountAdmin(plainAccount.accountId))
    }

    @Test
    fun duplicate_device_and_account_ignored() = runTest {
        val h = network()
        val pc = h.addOwnDevice("pc", at = 11_000L)
        val (member, _) = h.sponsor("member", at = 11_500L)
        runCurrent()

        val otherValues = addDeviceEvent(h.account, pc).copy(
            torEndpoint = TorEndpoint("impostor.onion"),
            deviceType = DeviceType.HEADLESS,
        )
        val dupDevice = h.deliver(h.oldPhone, 12_000L, otherValues)
        val dupAccount = h.deliver(h.oldPhone, 12_100L, addAccountEvent(member, displayName = "impostor"))
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(dupDevice))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(dupAccount))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(pc.deviceId))
        assertEquals(pc.torEndpoint, h.identity.getDeclaredTorEndpoint(pc.deviceId))
        assertEquals(DeviceType.DESKTOP, h.identity.getDeviceType(pc.deviceId))
        assertEquals("member", h.identity.getAccountIdentity(member.accountId)?.displayName)
    }

    @Test
    fun account_key_add_for_banned_account_is_ignored() = runTest {
        val h = network()
        val (doomedAccount, doomedDevice) = h.sponsor("doomed", at = 11_000L)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(doomedAccount.accountId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identity.getAccountStatus(doomedAccount.accountId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(doomedDevice.deviceId))

        // Leaked recovery key relayed backdated: rule 2 kills it at every position.
        val ghost = h.newDevice(doomedAccount, "ghost")
        val relayAdd = h.deliver(h.oldPhone, 12_000L, h.keyedAddEvent(doomedAccount, ghost), listOf(h.rootId()))
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(relayAdd))
        assertNull(h.identity.getDeviceIdentity(ghost.deviceId))
    }

    @Test
    fun remove_account_tombstones_devices_and_membership() = runTest {
        val h = network()

        val (leavingAccount, leavingDevice) = h.sponsor("leaving", at = 11_000L)
        runCurrent()
        assertEquals(
            listOf(h.account.accountId, leavingAccount.accountId).sortedBy { it.id },
            h.roomRepo.membersOfRoom(RoomId.GLOBAL).sortedBy { it.id })

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(leavingAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identity.getAccountStatus(leavingAccount.accountId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(leavingDevice.deviceId))
        assertEquals(listOf(h.account.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
        assertContains(h.seen, IdentityStateChange.AccountRemoved(leavingAccount.accountId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(leavingDevice.deviceId))
    }

    @Test
    fun concurrent_grant_revoke_siblings_resolve_deterministically() = runTest {
        for (grantArrivesFirst in listOf(true, false)) {
            val h = network()
            val (subject, _) = h.sponsor("subject", at = 11_000L)
            runCurrent()
            val frontier = h.frontier()
            val grant = h.node(h.oldPhone, 12_000L, GlobalEventPayload.GrantAdmin(subject.accountId), frontier)
            val revoke = h.node(h.oldPhone, 12_100L, GlobalEventPayload.RemoveAdmin(subject.accountId), frontier)
            val case = "grant arrives first: $grantArrivesFirst"

            // Each is folded on its own, so an arrival-order application would show.
            for (node in if (grantArrivesFirst) listOf(grant, revoke) else listOf(revoke, grant)) {
                h.store(node)
                runCurrent()
            }

            assertFalse(h.identity.isAccountAdmin(subject.accountId), case)
            assertEquals(VerificationState.VERIFIED, h.verdictOf(grant.messageId), case)
            assertEquals(VerificationState.VERIFIED, h.verdictOf(revoke.messageId), case)
            val adminChanges = h.seen.filter {
                it == IdentityStateChange.AdminGranted(subject.accountId) ||
                    it == IdentityStateChange.AdminRevoked(subject.accountId)
            }
            val expected = if (grantArrivesFirst) {
                listOf(
                    IdentityStateChange.AdminGranted(subject.accountId),
                    IdentityStateChange.AdminRevoked(subject.accountId),
                )
            } else {
                emptyList()
            }
            assertEquals(expected, adminChanges, case)
        }
    }

    @Test
    fun recovery_branch3_add_validates() = runTest {
        val h = network()
        val (_, relayer) = h.sponsor("relayer", at = 10_500L)

        // Recovery relay: any member transports the account-key authorization (§8.2).
        val recovered = h.newDevice(h.account, "recovered")
        h.deliver(relayer, 11_000L, h.keyedAddEvent(h.account, recovered))
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(recovered.deviceId))
        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(h.account.accountId, recovered.deviceId),
        )
    }

    @Test
    fun malformed_and_bad_signature_nodes_are_rejected() = runTest {
        val h = network()

        h.store(
            DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = RoomId.GLOBAL,
                senderAccountId = h.account.accountId,
                authorDeviceId = h.oldPhone.deviceId,
                prevIds = h.frontier(),
                createdAt = epochSeconds(11_000L),
                text = "not a control event",
            ),
        )
        val pc = h.newDevice(h.account, "pc")
        val wrongKey = h.crypto.generateSigningKeyPair()
        val badSig = h.node(
            h.oldPhone,
            11_100L,
            addDeviceEvent(h.account, pc),
            signWith = wrongKey.privateKey.bytes,
        )
        h.store(badSig)
        runCurrent()

        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            if (row.payload is DagPayload.Text) {
                assertEquals(VerificationState.REJECTED, row.verificationState)
            }
        }
        assertEquals(VerificationState.REJECTED, h.verdictOf(badSig.messageId))
        assertNull(h.identity.getDeviceIdentity(pc.deviceId))
    }

    @Test
    fun fold_eventOfUnknownKind_isUnsupportedAndNotFolded() = runTest {
        val h = network()

        val unknown = h.deliver(h.oldPhone, 11_000L, GlobalEventPayload.Unknown(0x7F, byteArrayOf(0x7F, 1, 2)))
        runCurrent()

        assertEquals(VerificationState.UNSUPPORTED, h.verdictOf(unknown))
    }

    @Test
    fun fold_globalEventWithUnknownBodyVersion_isUnsupported() = runTest {
        val h = network()
        val template = h.node(h.oldPhone, 11_000L, addAccountEvent(h.account))

        val node = h.newerNode(h.oldPhone, template)
        h.store(node)
        runCurrent()

        assertIs<DagPayload.Opaque>(node)
        assertEquals(VerificationState.UNSUPPORTED, h.verdictOf(node.messageId))
    }

    @Test
    fun fold_nodeOfUnknownType_isUnsupported() = runTest {
        val h = network()
        val template = h.node(h.oldPhone, 11_000L, addAccountEvent(h.account))

        val node = h.newerNode(h.oldPhone, template, typeByte = 0x7F)
        h.store(node)
        runCurrent()

        assertIs<DagPayload.Opaque>(node)
        assertEquals(VerificationState.UNSUPPORTED, h.verdictOf(node.messageId))
    }

    @Test
    fun fold_roomEventWithUnknownBodyVersionInGlobal_isRejected() = runTest {
        val h = network()
        val template = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId(Uuid.random()),
            senderAccountId = h.account.accountId,
            authorDeviceId = h.oldPhone.deviceId,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_000L),
            eventBytes = byteArrayOf(1),
        )

        val node = h.newerNode(h.oldPhone, template)
        h.store(node)
        runCurrent()

        assertIs<DagPayload.Opaque>(node)
        assertEquals(VerificationState.REJECTED, h.verdictOf(node.messageId))
    }

    @Test
    fun unknown_author_stays_pending_and_self_add_is_pending() = runTest {
        val h = network()

        // Keys no AddDevice ever introduced.
        val strangerX = h.newDevice(h.account, "stranger-x")
        val strangerZ = h.newDevice(h.account, "stranger-z")
        val otherFresh = h.newDevice(h.account, "other-fresh")
        // Never-introduced author with no self-introduction link → PENDING, never REJECTED.
        val orphan = h.deliver(strangerX, 11_000L, addDeviceEvent(h.account, otherFresh))
        // A fresh device authoring its own add past genesis: the only self-introduction
        // key is the genesis one, so the author is unresolvable → PENDING (unverifiable,
        // not provably forged). Unilateral onboarding stays closed either way.
        val selfAdd = h.deliver(strangerZ, 11_100L, addDeviceEvent(h.account, strangerZ))
        runCurrent()

        assertEquals(VerificationState.PENDING, h.verdictOf(orphan))
        assertNull(h.identity.getDeviceIdentity(otherFresh.deviceId))
        assertEquals(VerificationState.PENDING, h.verdictOf(selfAdd))
        assertNull(h.identity.getDeviceIdentity(strangerZ.deviceId))
    }

    @Test
    fun boot_on_empty_room_is_silent_noop() = runTest {
        val h = newHarness()
        h.start()
        runCurrent()

        assertTrue(h.seen.isEmpty())
        assertTrue(h.roomRepo.membersOfRoom(RoomId.GLOBAL).isEmpty())
    }


    @Test
    fun counter_ban_against_owner_device_kills_attacker_only() = runTest {
        val h = network()
        val (_, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        // B (a grant-derived admin) bans the old phone (an OWNER device) at the
        // frontier: admins cannot remove the owner's devices, so the ban is ignored
        // whole — the owner's repair path survives.
        h.become(deviceB)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))

        // Forged counter-ban by the still-active old phone: positioned after device B
        // exists (authorization-plausible) but forked off the root (concurrent with
        // the ignored ban — outside its ancestry, as every post-hoc forgery is).
        // No opposing pair forms (the ignored ban minted no seal): the owner's ban
        // stands alone and the attacker falls.
        val forged = h.deliver(
            h.oldPhone,
            12_000L,
            GlobalEventPayload.RemoveDevice(deviceB.deviceId),
            listOf(h.rootId()),
        )
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceB.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceB.deviceId))
        assertTrue(h.seen.none {
            it is IdentityStateChange.DeviceRemoved && it.deviceId == h.oldPhone.deviceId
        })
    }

    @Test
    fun counter_ban_grant_derived_mutual_destruction() = runTest {
        val h = network()
        // The duel runs between two grant-derived admins (the owner is exempt from
        // mutual destruction, so neither side may hold the slot here).
        val (_, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()
        val (_, deviceC) = h.sponsor("admin-c", grantAdmin = true, at = 11_500L)
        runCurrent()

        // True order: B bans C's device at the frontier.
        h.become(deviceB)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceC.deviceId)
        runCurrent()

        // Forged counter-ban: positioned after device B exists (so the forgery is
        // authorization-plausible and genuinely threatens the honest ban) but forked off
        // the root (concurrent with it — outside its ancestry, as every post-hoc forgery
        // is). Sorts before the honest ban, voids nothing.
        val forged = h.deliver(deviceC, 12_000L, GlobalEventPayload.RemoveDevice(deviceB.deviceId), listOf(h.rootId()))
        runCurrent()

        // Mutual destruction: the forgery is valid at its position (C still admin), and so
        // is the real ban (B's adminship is independent of the forgery) — both banned.
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceC.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceB.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceC.deviceId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceB.deviceId))
    }

    @Test
    fun sequential_duel_first_mover_wins() = runTest {
        val h = network()
        val (_, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        // First mover: the old phone bans device B at the frontier.
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceB.deviceId)
        runCurrent()

        // Retaliation chained off the frontier (sequential — the first ban is in its
        // ancestry): the author is tombstoned with no pair exemption → ignored.
        val retaliation = h.deliver(deviceB, 13_500L, GlobalEventPayload.RemoveDevice(h.oldPhone.deviceId))
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceB.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(retaliation))
    }

    @Test
    fun non_admin_forged_ban_is_void() = runTest {
        val h = network()
        val (_, plainDevice) = h.sponsor("plain", at = 11_000L)
        val (_, victimDevice) = h.sponsor("victim", at = 11_500L)
        runCurrent()

        // No opposing ban exists, and the author is neither admin nor the target's sibling:
        // fails the rule on its own merits — forms no pair, drags nobody down.
        val forged = h.deliver(plainDevice, 12_000L, GlobalEventPayload.RemoveDevice(victimDevice.deviceId))
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(victimDevice.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(plainDevice.deviceId))
    }

    @Test
    fun counter_demotion_backdated_forgery_demotes_both() = runTest {
        val h = network()
        val (accountB, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()
        // Third admin C: the duel below runs between the two grant-derived admins
        // (the owner is irrevocable).
        val (accountC, deviceC) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        // True order: B demotes C at the frontier.
        h.become(deviceB)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(accountC.accountId)
        runCurrent()
        assertFalse(h.identity.isAccountAdmin(accountC.accountId))

        // Forged counter-demotion: positioned after account B exists (so the forgery is
        // authorization-plausible and genuinely threatens the honest demotion) but forked
        // off the root (concurrent with it — outside its ancestry, as every post-hoc
        // forgery is). Sorts before the honest demotion, voids nothing.
        val forged = h.deliver(deviceC, 12_000L, GlobalEventPayload.RemoveAdmin(accountB.accountId), listOf(h.rootId()))
        runCurrent()

        // Mutual destruction at the admin level: both demoted, both verdicts VERIFIED.
        assertFalse(h.identity.isAccountAdmin(accountC.accountId))
        assertFalse(h.identity.isAccountAdmin(accountB.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(accountB.accountId))

        val verdicts = h.verdicts()
        val seenSize = h.seen.size
        h.refold()
        runCurrent()
        assertEquals(verdicts, h.verdicts())
        assertEquals(seenSize, h.seen.size)
    }

    @Test
    fun ban_survives_backdated_self_serving_demotion() = runTest {
        val h = network()
        val (_, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()
        // Third admin C: the banner (the owner is irrevocable, so the duel
        // runs between grant-derived admins).
        val (accountC, deviceC) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        // True order: C bans the rogue device at the frontier.
        h.become(deviceC)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceB.deviceId)
        runCurrent()

        // The rogue counter-demotes C, backdated to sort before the ban. A ban
        // target can't demote its way out: self-serving demotions don't disqualify
        // the banner, and the carried ban then voids the demotion — a single ban
        // suffices, no demote → ban → re-grant round-trip.
        val forged = h.deliver(deviceB, 12_000L, GlobalEventPayload.RemoveAdmin(accountC.accountId), listOf(h.rootId()))
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceB.deviceId))
        assertTrue(h.identity.isAccountAdmin(accountC.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceB.deviceId))
    }

    @Test
    fun demote_then_regrant_restores_admin() = runTest {
        val h = network()
        val (accountB, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        val (plainAccount, _) = h.sponsor("plain", at = 12_000L)
        // Third admin C: demotes B (the owner is irrevocable, so the suite
        // exercises demotion on a grant-derived admin).
        val (accountC, deviceC) = h.sponsor("admin-c", grantAdmin = true, at = 12_500L)
        runCurrent()

        h.become(deviceC)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(accountB.accountId)
        runCurrent()
        assertFalse(h.identity.isAccountAdmin(accountB.accountId))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(accountB.accountId))

        // A surviving admin re-grants: a new interval opens, positional validity returns.
        h.tickTo(14_000L)
        h.projector.publishGrantAdmin(accountB.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountAdmin(accountB.accountId))

        // Post-re-grant admin acts by B are valid again.
        h.become(deviceB)
        h.tickTo(15_000L)
        h.projector.publishGrantAdmin(plainAccount.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountAdmin(plainAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(plainAccount.accountId))
        assertTrue(h.identity.isAccountAdmin(accountC.accountId))
    }

    @Test
    fun owner_demotion_and_removal_are_ignored() = runTest {
        val h = network()
        val (_, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        h.become(deviceB)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(h.account.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountAdmin(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))

        h.tickTo(14_000L)
        h.projector.publishRemoveAccount(h.account.accountId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountAdmin(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertEquals(h.account.accountId, h.identity.getOwnerAccountId())
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun owner_handover_transfers_owner_and_removes_leaver() = runTest {
        val h = network()
        h.tickTo(11_000L)
        val (successorAccount, successorDevice) = h.sponsor("successor")
        runCurrent()

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successorAccount.accountId)
        runCurrent()

        // Leaver tombstoned with all its devices; the successor is admin + owner
        // atomically — one event, no zero-owner window.
        assertEquals(IdentityStatus.BANNED, h.identity.getAccountStatus(h.account.accountId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(successorAccount.accountId))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(successorDevice.deviceId))
        assertTrue(h.identity.isAccountAdmin(successorAccount.accountId))
        assertTrue(h.identity.isAccountOwner(successorAccount.accountId))
        assertFalse(h.identity.isAccountOwner(h.account.accountId))
        assertEquals(successorAccount.accountId, h.identity.getOwnerAccountId())
        assertContains(
            h.seen,
            IdentityStateChange.OwnerTransferred(h.account.accountId, successorAccount.accountId),
        )
        assertContains(h.seen, IdentityStateChange.AdminGranted(successorAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AccountRemoved(h.account.accountId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(h.oldPhone.deviceId))
        assertEquals(listOf(successorAccount.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
    }

    @Test
    fun owner_leave_without_successor_is_noop() = runTest {
        val h = network()

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId)
        runCurrent()

        // The owner slot is never empty: the leaver stays OWNER and ACTIVE.
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertEquals(h.account.accountId, h.identity.getOwnerAccountId())
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
        assertTrue(h.seen.none { it is IdentityStateChange.AccountRemoved })
    }

    @Test
    fun handover_with_unknown_successor_is_noop() = runTest {
        val h = network()

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, AccountId("ghost-account"))
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertEquals(
            VerificationState.VERIFIED,
            h.verdictOf(
                h.nodesOf<GlobalEventPayload.RemoveAccount> { it.targetAccountId == h.account.accountId }
                    .single().messageId,
            ),
        )
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun handover_with_self_successor_is_noop() = runTest {
        val h = network()

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, h.account.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun handover_with_device_less_successor_is_noop() = runTest {
        val h = network()

        // A device-less ACTIVE account: sponsored AddAccount with no paired AddDevice
        // (inert until a device lands — handing the slot to it would soft-lock the owner).
        val ghostAccount = h.newAccount("ghost")
        h.tickTo(11_000L)
        h.deliver(h.oldPhone, 11_000L, addAccountEvent(ghostAccount))
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(ghostAccount.accountId))

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, ghostAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertFalse(h.identity.isAccountOwner(ghostAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun handover_with_relay_only_successor_is_noop() = runTest {
        val h = network()
        h.tickTo(11_000L)
        // An account whose only device is a headless relay cannot author room content: not a valid owner.
        val (relayAccount, _) = h.sponsor("relay", deviceType = DeviceType.HEADLESS)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(relayAccount.accountId))

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, relayAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(h.account.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertFalse(h.identity.isAccountOwner(relayAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun non_owner_remove_with_successor_is_ignored_whole() = runTest {
        val h = network()
        h.tickTo(11_000L)
        val (plainAccount, _) = h.sponsor("plain")
        val (successorAccount, _) = h.sponsor("successor")
        runCurrent()
        val (_, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        // B is admin, so the removal alone would be valid — the smuggled successor
        // field poisons it whole instead.
        h.become(deviceB)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(plainAccount.accountId, successorAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(plainAccount.accountId))
        assertFalse(h.identity.isAccountOwner(successorAccount.accountId))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
        assertTrue(h.seen.none { it is IdentityStateChange.AccountRemoved })
    }

    @Test
    fun competing_handovers_first_wins() = runTest {
        val h = network()
        val (successor1, _) = h.sponsor("successor-1", at = 11_000L)
        val (successor2, _) = h.sponsor("successor-2")
        runCurrent()
        val beforeHandover = h.frontier()

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successor1.accountId)
        runCurrent()
        // Written without having seen the first: concurrent with it, and after it in canonical order.
        val second = h.deliver(
            h.oldPhone,
            14_000L,
            GlobalEventPayload.RemoveAccount(h.account.accountId, successor2.accountId),
            beforeHandover,
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(second))
        assertTrue(h.identity.isAccountOwner(successor1.accountId))
        assertFalse(h.identity.isAccountOwner(successor2.accountId))
        assertEquals(successor1.accountId, h.identity.getOwnerAccountId())
        assertEquals(
            listOf(
                IdentityStateChange.OwnerTransferred(h.account.accountId, successor1.accountId),
            ),
            h.seen.filterIsInstance<IdentityStateChange.OwnerTransferred>(),
        )
    }

    @Test
    fun backdated_handover_by_banned_owner_device_is_ignored() = runTest {
        val h = network()
        h.tickTo(11_000L)
        val (successorAccount, _) = h.sponsor("successor")
        runCurrent()

        // The owner device removes itself (own-account path — honored).
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(h.oldPhone.deviceId))

        // A backdated handover by the banned device, forked off the root (outside the
        // ban's ancestry, as every post-hoc forgery is) — the author cut voids it.
        val forged = h.deliver(
            h.oldPhone,
            12_000L,
            GlobalEventPayload.RemoveAccount(h.account.accountId, successorAccount.accountId),
            listOf(h.rootId()),
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertTrue(h.identity.isAccountOwner(h.account.accountId))
        assertFalse(h.identity.isAccountOwner(successorAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun backdated_handover_by_banned_successor_device_is_ignored() = runTest {
        val h = network()

        // Legitimate handover first: genesis A hands over to successor S.
        h.tickTo(11_000L)
        val (successorAccount, successorDevice) = h.sponsor("successor")
        // A second member T, for the forged handover to name (positionally valid).
        h.tickTo(11_500L)
        val (targetAccount, _) = h.sponsor("target")
        runCurrent()
        h.tickTo(12_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successorAccount.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountOwner(successorAccount.accountId))

        // S discards its own device (own-account path — honored, seals).
        h.become(successorDevice)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(successorDevice.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(successorDevice.deviceId))

        // A backdated handover by the banned successor device, forked off the root
        // (outside the ban's ancestry, as every post-hoc forgery is). The carried
        // tombstone must not kill the successor's own intro mid-loop — rule 2 governs
        // re-entry, not the historical intro of an already-banned device — or the ban
        // could never re-mint and the oscillation would keep the forged handover.
        val forged = h.deliver(
            successorDevice,
            12_500L,
            GlobalEventPayload.RemoveAccount(successorAccount.accountId, targetAccount.accountId),
            listOf(h.rootId()),
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertEquals(IdentityStatus.ACTIVE, h.identity.getAccountStatus(successorAccount.accountId))
        assertTrue(h.identity.isAccountOwner(successorAccount.accountId))
        assertEquals(successorAccount.accountId, h.identity.getOwnerAccountId())
        assertFalse(h.identity.isAccountOwner(targetAccount.accountId))
        assertEquals(
            listOf(IdentityStateChange.OwnerTransferred(h.account.accountId, successorAccount.accountId)),
            h.seen.filterIsInstance<IdentityStateChange.OwnerTransferred>(),
        )
    }

    @Test
    fun backdated_grant_by_demoted_admin_is_void() = runTest {
        val h = network()
        val (accountB, deviceB) = h.sponsor("admin-b", grantAdmin = true, at = 11_000L)
        runCurrent()

        val (plainAccount, _) = h.sponsor("plain", at = 12_000L)
        // Third admin C so the demotion below targets a grant-derived admin
        // (the owner is irrevocable).
        val (_, deviceC) = h.sponsor("admin-c2", grantAdmin = true, at = 12_500L)
        runCurrent()

        // C demotes B at the frontier…
        h.become(deviceC)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(accountB.accountId)
        runCurrent()
        assertFalse(h.identity.isAccountAdmin(accountB.accountId))

        // …then B forges a grant positioned before the demotion (but after B's own
        // add, so the forgery is authorization-plausible): outside the demotion's
        // seal (the demoter never vouched for it) → ignored, stored VERIFIED.
        val forged = h.deliver(
            deviceB,
            12_600L,
            GlobalEventPayload.GrantAdmin(plainAccount.accountId),
            listOf(h.rootId()),
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertFalse(h.identity.isAccountAdmin(plainAccount.accountId))
    }

    @Test
    fun owner_device_ban_ignored_own_retaliation_stands() = runTest {
        val h = network()

        // Sibling device G on the genesis account.
        val siblingG = h.addOwnDevice("sibling-g", at = 11_000L)
        runCurrent()

        // Account X sponsored, then granted admin by G.
        val (accountX, deviceX) = h.sponsor("x", at = 11_500L)
        h.become(siblingG)
        h.tickTo(12_000L)
        h.projector.publishGrantAdmin(accountX.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountAdmin(accountX.accountId))

        // X bans the old phone (an OWNER device) at the frontier: ignored whole —
        // admins cannot remove the owner's devices.
        h.become(deviceX)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        val banXId = h.nodesOf<GlobalEventPayload.RemoveDevice> { it.targetDeviceId == h.oldPhone.deviceId }
            .first().messageId
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))

        // The old phone removes its sibling G (own-account path, unaffected by the
        // ignored ban): the owner's housekeeping still works. Honest-shaped removal
        // off the full frontier — everything the remover synced stays inside the
        // (trivially single-revocation) seal, so third-party adminship is untouched.
        val retaliation = h.deliver(h.oldPhone, 13_500L, GlobalEventPayload.RemoveDevice(siblingG.deviceId))
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(siblingG.deviceId))
        assertTrue(h.identity.isAccountAdmin(accountX.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(retaliation))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(banXId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(siblingG.deviceId))
    }

    @Test
    fun owner_narrow_removal_seals_outside_grant() = runTest {
        val h = network()

        // Sibling device G on the genesis account.
        val siblingG = h.addOwnDevice("sibling-g", at = 11_000L)
        runCurrent()

        // Account X sponsored, then granted admin by G.
        val (accountX, deviceX) = h.sponsor("x", at = 11_500L)
        h.become(siblingG)
        h.tickTo(12_000L)
        h.projector.publishGrantAdmin(accountX.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountAdmin(accountX.accountId))

        // X bans the old phone (an OWNER device) at the frontier: ignored whole.
        h.become(deviceX)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))

        // Forgery-shaped removal of G off a stale fork: the grant sits outside the
        // ban's ancestry, so the seal voids it — the standard seal collateral (§3),
        // recoverable by re-grant. The owner exemption covers being targeted, not
        // the collateral of owner-authored narrow bans: a single revocation folds
        // stably with no oscillation to resurrect the grant.
        val gAddId = h.nodesOf<GlobalEventPayload.AddDevice> { it.deviceId == siblingG.deviceId }.first().messageId
        val retaliation = h.deliver(
            h.oldPhone,
            12_500L,
            GlobalEventPayload.RemoveDevice(siblingG.deviceId),
            listOf(gAddId),
        )
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identity.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(siblingG.deviceId))
        assertFalse(h.identity.isAccountAdmin(accountX.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(retaliation))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(siblingG.deviceId))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(accountX.accountId))
    }

    @Test
    fun granter_ban_cycle_resolves_against_attacker() = runTest {
        val h = network()

        // The 6.2 cycle runs between grant-derived accounts only (no owner principal
        // may appear: owner devices are unbannable and would dissolve the cycle).
        // Granter G grants the banner X; the attacker A is a third admin.
        val (_, deviceG) = h.sponsor("granter", grantAdmin = true, at = 11_000L)
        runCurrent()

        val (accountX, deviceX) = h.sponsor("x", at = 11_500L)
        val (_, deviceA) = h.sponsor("attacker", grantAdmin = true, at = 11_600L)
        h.become(deviceG)
        h.tickTo(12_000L)
        h.projector.publishGrantAdmin(accountX.accountId)
        runCurrent()
        assertTrue(h.identity.isAccountAdmin(accountX.accountId))

        // True order: X bans the attacker at the frontier.
        h.become(deviceX)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceA.deviceId)
        val banXId = h.nodesOf<GlobalEventPayload.RemoveDevice> { it.targetDeviceId == deviceA.deviceId }
            .first().messageId
        runCurrent()

        // Retaliation: the attacker bans its granter G — positionally valid (G's grant
        // synced long before), but forked off a stale frontier that excludes G's grant,
        // so the grant is outside the ban's ancestry. Two self-consistent fixpoints;
        // the oscillation tie-break keeps the maximal-revocation one.
        val gAddId = h.nodesOf<GlobalEventPayload.AddDevice> { it.deviceId == deviceG.deviceId }.first().messageId
        val forged = h.deliver(deviceA, 12_500L, GlobalEventPayload.RemoveDevice(deviceG.deviceId), listOf(gAddId))
        runCurrent()

        // The attacker is banned (its own revocation stands); the banner's adminship is
        // intact. Collateral, per the contested-principal-loses doctrine: the validly-
        // positioned retaliation takes the innocent granter G down with the attacker —
        // griefing-only, auditable, recoverable by re-adding G with a fresh device id.
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceA.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(deviceG.deviceId))
        assertTrue(h.identity.isAccountAdmin(accountX.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(banXId))
    }

    // ------------------------------------------------------------------
    // Fuzz property tests (§9): seeded adversarial graphs over the same harness.
    // The retaliation invariant under test: post-revocation forgeries by the revoked
    // principal change nothing — the revoked stay revoked, nobody else moves.
    // ------------------------------------------------------------------

    private data class FuzzSnapshot(
        val roleStatuses: Map<String, String?>,
        val verdicts: Map<MessageId, VerificationState>,
        val seenSize: Int,
    )

    /** The honest prefix of one fuzz world: a sibling pair on the genesis account, one to be banned by the other. */
    private class FuzzPrefix(
        val harness: ProjectorHarness,
        val random: Random,
        val victim: TestDevice,
        val banner: TestDevice,
        val sibling: TestDevice,
        val extraAccount: TestAccount?,
        val extraDevice: TestDevice?,
    )

    private suspend fun snapshotOf(world: FuzzPrefix): FuzzSnapshot {
        val h = world.harness
        val roles = LinkedHashMap<String, String?>()
        roles["victim"] = h.identity.getDeviceStatus(world.victim.deviceId)?.name
        roles["banner"] = h.identity.getDeviceStatus(world.banner.deviceId)?.name
        roles["sibling"] = h.identity.getDeviceStatus(world.sibling.deviceId)?.name
        roles["extra"] = world.extraDevice?.let { h.identity.getDeviceStatus(it.deviceId)?.name }
        roles["genesisAdmin"] = h.identity.isAccountAdmin(h.account.accountId).toString()
        roles["genesisOwner"] = h.identity.isAccountOwner(h.account.accountId).toString()
        roles["extraAdmin"] = world.extraAccount?.let { h.identity.isAccountAdmin(it.accountId).toString() }
        return FuzzSnapshot(roles, h.verdicts(), h.seen.size)
    }

    /** Identical for a given seed, up to but without the honest ban. */
    private suspend fun TestScope.fuzzPrefix(seed: Int): FuzzPrefix {
        val random = Random(seed)
        val h = network()

        // Sibling always present: keeps banner/victim selection total.
        val d1 = h.addOwnDevice("d1", at = 11_000L)
        runCurrent()

        // Optional sponsored account, optionally admin.
        var extra: Pair<TestAccount, TestDevice>? = null
        if (random.nextBoolean()) {
            extra = h.sponsor("a1", grantAdmin = random.nextBoolean(), at = 11_500L)
            runCurrent()
        }

        // Banner: the other genesis device — same account as the victim, so the honest
        // ban always lands via the own-account path. A cross-account admin cannot ban
        // an owner-account device (the ban would be ignored, the "banned" victim would
        // stay ACTIVE, and the retaliation invariant under test would be void) — the
        // optional a1 admin still feeds forgery variety.
        val victim = if (random.nextBoolean()) h.oldPhone else d1
        val banner = if (victim.deviceId == h.oldPhone.deviceId) d1 else h.oldPhone
        return FuzzPrefix(h, random, victim, banner, d1, extra?.first, extra?.second)
    }

    private suspend fun TestScope.publishHonestBan(world: FuzzPrefix) {
        world.harness.become(world.banner)
        world.harness.tickTo(14_000L)
        world.harness.projector.publishRemoveDevice(world.victim.deviceId)
        runCurrent()
    }

    /**
     * 1 to 4 post-ban forgeries. Placement is pinned, not random: every forgery branches off the root
     * with a fixed per-index timestamp that avoids all honest ticks (10_000/11_000/11_500/14_000).
     * Random stale subsets and random timestamps were tried here and produced run-varying canonical
     * positions with no change in the security-relevant shapes (backdated + concurrent + outside the
     * ban's ancestry hold in all cases). (Multi-level forged chains and sequential-position forgeries
     * are covered by the deterministic backdated_add_cascade and sequential_duel tests.)
     *
     * Returns the ids of the devices the forgeries tried to add.
     */
    private suspend fun TestScope.storeForgeries(world: FuzzPrefix, seed: Int): List<PeerId> {
        val h = world.harness
        val random = world.random
        val victim = world.victim
        val banner = world.banner
        val forgedIds = mutableListOf<PeerId>()
        val root = listOf(h.rootId())
        val slots = longArrayOf(10_500L, 11_250L, 12_500L, 13_500L)
        repeat(1 + random.nextInt(4)) { i ->
            val at = slots[i]
            when (random.nextInt(4)) {
                // Backdated branch-1 add by the banned victim.
                0 -> {
                    val fresh = h.newDevice(h.account, "fuzz-$seed-$i")
                    forgedIds.add(fresh.deviceId)
                    h.deliver(victim, at, addDeviceEvent(h.account, fresh), root)
                }
                // Backdated grant by the victim's (still admin) account.
                1 -> {
                    val extra = world.extraAccount
                    val target = if (extra != null && random.nextBoolean()) extra else h.account
                    h.deliver(victim, at, GlobalEventPayload.GrantAdmin(target.accountId), root)
                }
                // Duplicate re-add of the victim (tombstone stands).
                2 -> {
                    val author = if (random.nextBoolean()) victim else banner
                    h.deliver(author, at, addDeviceEvent(h.account, victim), root)
                }
                // Banned-author removal of an uninvolved third device: void, and
                // (unlike a counter-ban of the banner, which forms a genuine opposing
                // pair) it threatens no honest chain, so the loop converges without
                // oscillation. The banner itself is excluded as a target here —
                // counter-bans have dedicated tests.
                else -> {
                    val pool = (listOf(h.oldPhone, world.sibling) + listOfNotNull(world.extraDevice)).filter {
                        it.deviceId != victim.deviceId && it.deviceId != banner.deviceId
                    }
                    if (pool.isEmpty()) {
                        h.deliver(banner, at, addDeviceEvent(h.account, victim), root)
                    } else {
                        h.deliver(victim, at, GlobalEventPayload.RemoveDevice(pool.random(random).deviceId), root)
                    }
                }
            }
            runCurrent()
        }
        return forgedIds
    }

    @Test
    fun fuzz_post_ban_forgeries_change_nothing() = runTest {
        repeat(25) { seed ->
            // Same honest prefix twice (identical randomness); forgeries only in run B.
            // Role outcomes must match exactly; forged devices must never materialize.
            val honest = fuzzPrefix(seed)
            publishHonestBan(honest)
            val attacked = fuzzPrefix(seed)
            publishHonestBan(attacked)
            val forgedDeviceIds = storeForgeries(attacked, seed)

            assertEquals(snapshotOf(honest).roleStatuses, snapshotOf(attacked).roleStatuses, "seed $seed")
            for (id in forgedDeviceIds) {
                assertNull(attacked.harness.identity.getDeviceIdentity(id), "seed $seed")
            }
            // Refold stability on the attacked world: re-triggering a fold over the
            // identical stored set changes no verdict, no status, no emission.
            val before = snapshotOf(attacked)
            attacked.harness.refold()
            runCurrent()
            assertEquals(before, snapshotOf(attacked), "seed $seed")
            closeHarnesses()
        }
    }

    @Test
    fun fuzz_counter_ban_never_rescues_attacker() = runTest {
        val forgedSortsFirst = mutableSetOf<Boolean>()
        val forgedArrivesFirst = mutableSetOf<Boolean>()
        val ancestries = mutableSetOf<Int>()
        repeat(25) { seed ->
            val world = fuzzPrefix(seed)
            val h = world.harness
            val random = world.random
            // What the forger may claim to have seen: any stale view from which its target exists.
            val views = listOf(listOf(h.rootId()), h.frontier())
            val view = random.nextInt(views.size)
            // Plausible counter-ban, concurrent with the honest one; sorting before or after it.
            val earlier = random.nextBoolean()
            val forgedAt = (if (earlier) 12_000L else 14_001L) + random.nextInt(1_000)
            val honest = h.node(world.banner, 14_000L, GlobalEventPayload.RemoveDevice(world.victim.deviceId))
            val forged = h.node(
                world.victim,
                forgedAt,
                GlobalEventPayload.RemoveDevice(world.banner.deviceId),
                views[view],
            )
            val forgedFirst = random.nextBoolean()
            for (node in if (forgedFirst) listOf(forged, honest) else listOf(honest, forged)) {
                h.store(node)
                runCurrent()
            }
            ancestries += view
            forgedSortsFirst += forgedAt < 14_000L
            forgedArrivesFirst += forgedFirst

            // Mutual destruction: the attacker is banned in every order, and refolds are stable.
            val case = "seed $seed"
            assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(world.victim.deviceId), case)
            assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(world.banner.deviceId), case)
            assertEquals(VerificationState.VERIFIED, h.verdictOf(honest.messageId), case)
            assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId), case)
            val before = snapshotOf(world)
            h.refold()
            runCurrent()
            assertEquals(before, snapshotOf(world), case)
            closeHarnesses()
        }
        assertEquals(setOf(0, 1), ancestries, "the seeds cover both ancestries")
        assertEquals(setOf(true, false), forgedSortsFirst, "the seeds cover both canonical orders")
        assertEquals(setOf(true, false), forgedArrivesFirst, "the seeds cover both arrival orders")
    }

    @Test
    fun set_signed_prekey_peer_rotation_replaces_stored_spk() = runTest {
        val h = network()
        lateinit var initial: SignedPreKey
        val (_, newcomer) = h.sponsor(
            "newcomer",
            signedPreKey = { h.spk(it).also { made -> initial = made } },
            at = 11_000L,
        )
        runCurrent()
        assertEquals(initial.id, h.identity.getActiveSignedPreKeyForDevice(newcomer.deviceId)?.id)

        val rotated = h.rotatedSpk(newcomer)
        h.become(newcomer)
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        val active = assertNotNull(h.identity.getActiveSignedPreKeyForDevice(newcomer.deviceId))
        assertEquals(rotated.id, active.id)
        assertEquals(rotated.publicKey, active.publicKey)
        assertEquals(listOf(rotated.id), h.identity.getSignedPreKeyIds(newcomer.deviceId))
        assertEquals(rotated.id, h.identity.getDeviceIdentity(newcomer.deviceId)?.signedPreKey?.id)
    }

    @Test
    fun set_signed_prekey_with_bad_signature_keeps_current_spk() = runTest {
        val h = network()
        lateinit var initial: SignedPreKey
        val (_, newcomer) = h.sponsor(
            "newcomer",
            signedPreKey = { h.spk(it).also { made -> initial = made } },
            at = 11_000L,
        )
        runCurrent()

        val forged = tampered(h.rotatedSpk(newcomer))
        h.become(newcomer)
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(forged)
        runCurrent()

        assertEquals(initial.id, h.identity.getActiveSignedPreKeyForDevice(newcomer.deviceId)?.id)
    }

    @Test
    fun set_signed_prekey_local_rotation_retires_old_and_activates_pending() = runTest {
        val h = newHarness()
        val initial = seedLocalIdentity(h)
        h.start()
        h.genesis()
        runCurrent()

        val rotated = h.rotatedSpk(h.oldPhone)
        h.identity.insertPendingSignedPreKey(rotated, epochSeconds(10_500L))
        h.tickTo(11_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        val byId = h.identity.getLocalSignedPreKeys().associateBy { it.preKey.id }
        assertEquals(SignedPreKeyStatus.RETIRED, byId.getValue(initial.id).status)
        assertEquals(SignedPreKeyStatus.ACTIVE, byId.getValue(rotated.id).status)
        assertEquals(rotated.id, h.identity.getActiveSignedPreKeyForDevice(h.oldPhone.deviceId)?.id)
    }

    private fun avatarRef(): MediaRef = MediaRef(FileId("c".repeat(64)), "image/png", 100L, null)

    @Test
    fun commit_metadataNode_writesNameEntriesAndMedia() = runTest {
        val h = network()

        publishMetadata(
            h,
            entries = listOf(MetadataEntry("name", "Ada L."), MetadataEntry("bio", "hello")),
            media = listOf(MediaEntry("avatar", avatarRef())),
        )
        runCurrent()

        val subject = MetadataSubject.Account(h.account.accountId)
        assertEquals("Ada L.", h.identity.getAccountIdentity(h.account.accountId)?.displayName)
        assertEquals(listOf(MetadataEntry("bio", "hello")), h.metadata.entriesOf(subject, RoomId.GLOBAL))
        assertEquals(
            listOf(StoredMediaRef(subject, RoomId.GLOBAL, "avatar", avatarRef())),
            h.metadata.mediaOf(subject, RoomId.GLOBAL),
        )
    }

    @Test
    fun commit_metadataOverBudget_dropsWholeEntries() = runTest {
        val h = newHarness()
        h.config.value = OrchestratorConfig(metadataBudgetBytes = 16)
        h.start()
        h.genesis()
        runCurrent()

        publishMetadata(
            h,
            listOf(
                MetadataEntry("name", "Ada"),
                MetadataEntry("a", "x".repeat(40)),
                MetadataEntry("b", "short"),
            ),
        )
        runCurrent()

        assertEquals(
            listOf(MetadataEntry("b", "short")),
            h.metadata.entriesOf(MetadataSubject.Account(h.account.accountId), RoomId.GLOBAL),
        )
    }

    @Test
    fun commit_noMetadataNode_keepsAddAccountNameAndNoRows() = runTest {
        val h = network()

        val subject = MetadataSubject.Account(h.account.accountId)
        assertEquals(h.account.displayName, h.identity.getAccountIdentity(h.account.accountId)?.displayName)
        assertTrue(h.metadata.entriesOf(subject, RoomId.GLOBAL).isEmpty())
        assertTrue(h.metadata.mediaOf(subject, RoomId.GLOBAL).isEmpty())
        assertTrue(h.seen.none { it is IdentityStateChange.AccountMetadataChanged })
    }

    @Test
    fun commit_metadataNodeChange_emitsAccountMetadataChangedOncePerChange() = runTest {
        val h = network()

        publishMetadata(h, listOf(MetadataEntry("name", "One")))
        runCurrent()
        publishMetadata(h, listOf(MetadataEntry("name", "Two")), at = 12_000L)
        runCurrent()

        assertEquals(
            listOf(
                IdentityStateChange.AccountMetadataChanged(h.account.accountId),
                IdentityStateChange.AccountMetadataChanged(h.account.accountId),
            ),
            h.seen.filterIsInstance<IdentityStateChange.AccountMetadataChanged>(),
        )
    }

    @Test
    fun commit_nothingMetadataRelatedChanged_doesNotReplaceRows() = runTest {
        val h = newHarness()
        val initial = seedLocalIdentity(h)
        h.start()
        h.genesis()
        runCurrent()
        publishMetadata(h, listOf(MetadataEntry("name", "One")))
        runCurrent()
        val replacesBefore = h.metadata.replaceCount

        val rotated = h.rotatedSpk(h.oldPhone)
        h.identity.insertPendingSignedPreKey(rotated, epochSeconds(11_500L))
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        assertEquals(replacesBefore, h.metadata.replaceCount)
    }

    @Test
    fun commit_budgetChange_rewritesRowsAndEmitsMetadataChanged() = runTest {
        val h = newHarness()
        val initial = seedLocalIdentity(h)
        h.config.value = OrchestratorConfig(metadataBudgetBytes = 16)
        h.start()
        h.genesis()
        runCurrent()
        publishMetadata(h, listOf(MetadataEntry("name", "Ada"), MetadataEntry("a", "x".repeat(40))))
        runCurrent()
        val subject = MetadataSubject.Account(h.account.accountId)
        assertTrue(h.metadata.entriesOf(subject, RoomId.GLOBAL).isEmpty())
        h.seen.clear()

        h.config.value = OrchestratorConfig(metadataBudgetBytes = 100)
        val rotated = h.rotatedSpk(h.oldPhone)
        h.identity.insertPendingSignedPreKey(rotated, epochSeconds(11_500L))
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        assertEquals(listOf(MetadataEntry("a", "x".repeat(40))), h.metadata.entriesOf(subject, RoomId.GLOBAL))
        assertEquals(
            listOf(IdentityStateChange.AccountMetadataChanged(h.account.accountId)),
            h.seen.filterIsInstance<IdentityStateChange.AccountMetadataChanged>(),
        )
    }

    @Test
    fun commit_bootBaseline_staysSilentOnStoredMetadata() = runTest {
        val h = network()
        publishMetadata(h, listOf(MetadataEntry("name", "One")))
        runCurrent()

        val rebooted = h.reboot().also { harnesses += it }
        runCurrent()

        assertEquals("One", rebooted.identity.getAccountIdentity(h.account.accountId)?.displayName)
        assertTrue(rebooted.seen.none { it is IdentityStateChange.AccountMetadataChanged })
    }

    @Test
    fun publishUpdateAccountMetadata_pushesHotMediaToOtherActiveMembers() = runTest {
        val h = network()
        val other = h.sponsor("other-member", at = 10_500L).first.accountId
        runCurrent()

        publishMetadata(
            h,
            entries = listOf(MetadataEntry("name", "Ada")),
            media = listOf(MediaEntry("avatar", avatarRef())),
        )
        runCurrent()

        assertEquals(listOf(avatarRef().fileId to other), h.attachments.pushes)
        assertEquals(1, h.nodesOf<GlobalEventPayload.UpdateAccountMetadata>().size)
    }

    private fun pushGateway(projectId: String = "yapyap-push"): DeviceService.PushGateway =
        DeviceService.PushGateway(FcmClientConfig(projectId, "1:2:android:3", "api-key", "2"))

    /** An entry from a newer writer: kind 2 is reserved for ICE servers, which this version does not read. */
    private fun unknownEntry(): DeviceService = DeviceService.Unknown(77, byteArrayOf(7, 7))

    /** Stores [event] in [h] as a node the genesis device authored elsewhere, as ingest would. */
    @Test
    fun publishSetDeviceServices_gateway_commitsItAndEmitsDeviceServicesChanged() = runTest {
        val h = network()

        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        runCurrent()

        val device = h.oldPhone.deviceId
        assertEquals(mapOf(device to listOf<DeviceService>(pushGateway())), h.identity.getActiveDeviceServices())
        assertEquals(
            listOf(IdentityStateChange.DeviceServicesChanged(device)),
            h.seen.filterIsInstance<IdentityStateChange.DeviceServicesChanged>(),
        )
    }

    @Test
    fun publishSetDeviceServices_emptyListAfterAGateway_withdrawsIt() = runTest {
        val h = network()
        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        runCurrent()

        h.tickTo(12_000L)
        h.projector.publishSetDeviceServices(emptyList())
        runCurrent()

        assertTrue(h.identity.getActiveDeviceServices().isEmpty())
        assertEquals(2, h.seen.count { it is IdentityStateChange.DeviceServicesChanged })
    }

    @Test
    fun commit_unknownServiceKindBesideAGateway_commitsBoth() = runTest {
        val h = network()

        val node = h.deliver(
            h.oldPhone,
            11_000L,
            GlobalEventPayload.SetDeviceServices(listOf(pushGateway(), unknownEntry())),
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(node))
        assertEquals(
            mapOf(h.oldPhone.deviceId to listOf(pushGateway(), unknownEntry())),
            h.identity.getActiveDeviceServices(),
        )
    }

    @Test
    fun commit_newerListWithoutTheGateway_withdrawsIt() = runTest {
        val h = network()
        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        runCurrent()

        h.deliver(h.oldPhone, 12_000L, GlobalEventPayload.SetDeviceServices(listOf(unknownEntry())))
        runCurrent()

        assertEquals(
            mapOf(h.oldPhone.deviceId to listOf(unknownEntry())),
            h.identity.getActiveDeviceServices(),
        )
    }

    @Test
    fun publishSetDeviceServices_unknownKind_isRefusedAndAppendsNothing() = runTest {
        val h = network()
        val stored = h.nodeCount()

        assertFailsWith<IllegalArgumentException> {
            h.projector.publishSetDeviceServices(listOf(pushGateway(), unknownEntry()))
        }

        assertEquals(stored, h.nodeCount())
    }

    @Test
    fun publishSetPushTarget_fcm_commitsItAndEmitsPushTargetChanged() = runTest {
        val h = network()

        val target = PushTarget.Fcm("project", "fcm-token")
        h.tickTo(11_000L)
        h.projector.publishSetPushTarget(target)
        runCurrent()

        assertEquals(target, h.identity.getPushTarget(h.oldPhone.deviceId))
        assertEquals(
            listOf(IdentityStateChange.PushTargetChanged(h.oldPhone.deviceId)),
            h.seen.filterIsInstance<IdentityStateChange.PushTargetChanged>(),
        )
    }

    @Test
    fun publishSetPushTarget_null_clearsTheTarget() = runTest {
        val h = network()
        h.tickTo(11_000L)
        h.projector.publishSetPushTarget(PushTarget.Fcm("project", "fcm-token"))
        runCurrent()

        h.tickTo(12_000L)
        h.projector.publishSetPushTarget(null)
        runCurrent()

        assertNull(h.identity.getPushTarget(h.oldPhone.deviceId))
        assertEquals(2, h.seen.count { it is IdentityStateChange.PushTargetChanged })
    }

    @Test
    fun commit_pushTargetOfUnknownKindAfterATarget_leavesNoTarget() = runTest {
        val h = network()
        h.tickTo(11_000L)
        h.projector.publishSetPushTarget(PushTarget.Fcm("project", "fcm-token"))
        runCurrent()

        val node = h.deliver(
            h.oldPhone,
            12_000L,
            GlobalEventPayload.SetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2))),
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(node))
        assertNull(h.identity.getPushTarget(h.oldPhone.deviceId))
    }

    @Test
    fun publishSetPushTarget_unknownKind_isRefusedAndAppendsNothing() = runTest {
        val h = network()
        val stored = h.nodeCount()

        assertFailsWith<IllegalArgumentException> {
            h.projector.publishSetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2)))
        }

        assertEquals(stored, h.nodeCount())
    }

    @Test
    fun commit_bannedDevice_clearsItsServicesAndPushTargetAndEmitsBothChanges() = runTest {
        val h = network()
        h.tickTo(11_000L)
        val (_, member) = h.sponsor("member")
        runCurrent()
        h.become(member)
        h.tickTo(12_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        h.projector.publishSetPushTarget(PushTarget.Fcm("project", "fcm-token"))
        runCurrent()
        assertTrue(member.deviceId in h.identity.getActiveDeviceServices())
        assertNotNull(h.identity.getPushTarget(member.deviceId))
        h.seen.clear()

        h.become(h.oldPhone)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(member.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identity.getDeviceStatus(member.deviceId))
        assertNull(h.identity.getPushTarget(member.deviceId))
        assertTrue(member.deviceId !in h.identity.getActiveDeviceServices())
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(member.deviceId))
        assertContains(h.seen, IdentityStateChange.DeviceServicesChanged(member.deviceId))
        assertContains(h.seen, IdentityStateChange.PushTargetChanged(member.deviceId))
    }

    @Test
    fun commit_bootBaseline_commitsStoredServicesAndTargetSilently() = runTest {
        val h = network()
        val target = PushTarget.Fcm("project", "fcm-token")
        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        h.projector.publishSetPushTarget(target)
        runCurrent()

        val rebooted = h.reboot().also { harnesses += it }
        runCurrent()

        assertEquals(
            listOf<DeviceService>(pushGateway()),
            rebooted.identity.getActiveDeviceServices()[h.oldPhone.deviceId],
        )
        assertEquals(target, rebooted.identity.getPushTarget(h.oldPhone.deviceId))
        assertTrue(
            rebooted.seen.none {
                it is IdentityStateChange.DeviceServicesChanged || it is IdentityStateChange.PushTargetChanged
            },
        )
    }
}
