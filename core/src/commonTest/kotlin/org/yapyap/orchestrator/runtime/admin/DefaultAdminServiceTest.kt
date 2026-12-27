package org.yapyap.orchestrator.runtime.admin

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.GlobalPublish
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultAdminServiceTest {

    private val memberAccount = AccountId("member-account")
    private val adminAccount = AccountId("admin-account")
    private val ownerAccount = AccountId("owner-account")
    private val bannedAccount = AccountId("banned-account")
    private val ghostAccount = AccountId("ghost-account")
    private val siblingDevice = PeerId("sibling-device")
    private val memberDevice = PeerId("member-device")
    private val ownerDevice = PeerId("owner-device")
    private val unknownDevice = PeerId("unknown-device")

    private val world = ServiceWorld()
    private val localAccount = world.localAccount
    private val localDevice = world.localDevice
    private val onboardingState = MutableStateFlow(OnboardingState.IDLE)
    private val service =
        DefaultAdminService(world.globalEvents, world.identities, world.stores.identity, onboardingState)

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun seedLocal(provisional: Boolean = false, role: AccountRole = AccountRole.ADMIN) =
        world.local(role, provisional)

    private suspend fun seedMember(provisionalDevice: Boolean = false) {
        world.account(memberAccount)
        world.device(memberAccount, memberDevice, provisional = provisionalDevice)
    }

    private suspend fun seedAdmin() = world.account(adminAccount, AccountRole.ADMIN)

    private suspend fun seedOwner() {
        world.account(ownerAccount, AccountRole.OWNER)
        world.device(ownerAccount, ownerDevice)
    }

    private suspend fun seedBanned() = world.account(bannedAccount, status = IdentityStatus.BANNED)

    /** Every admin action, each on a target it applies to, so only the rule under test can refuse it. */
    private val actions: List<Pair<String, suspend () -> Outcome<GlobalEventRefusal>>> = listOf(
        "grantAdmin" to { service.grantAdmin(memberAccount) },
        "revokeAdmin" to { service.revokeAdmin(adminAccount) },
        "removeAccount" to { service.removeAccount(memberAccount) },
        "removeDevice" to { service.removeDevice(memberDevice) },
        "setNetworkPolicyUrl" to { service.setNetworkPolicyUrl("https://example.org/network.toml") },
    )

    private suspend fun assertEachRefused(
        refusal: GlobalEventRefusal,
        cases: List<Pair<String, suspend () -> Outcome<GlobalEventRefusal>>>,
    ) {
        for ((case, run) in cases) assertEquals(Outcome.Refused(refusal), run(), case)
        assertEquals(emptyList(), world.globalEvents.published, "a refusal publishes nothing")
    }

    private fun assertPublished(expected: GlobalPublish, outcome: Outcome<GlobalEventRefusal>) {
        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(expected), world.globalEvents.published)
    }

    // --- rules that hold for every action ------------------------------------------------------------------

    @Test
    fun actions_localNotAdmin_refuseNotAdmin() = runTest {
        seedLocal(role = AccountRole.MEMBER)
        seedMember()
        seedAdmin()

        assertEachRefused(GlobalEventRefusal.NotAdmin, actions)
    }

    @Test
    fun actions_whileSyncing_refuseOnboardingActive() = runTest {
        seedLocal()
        seedMember()
        seedAdmin()
        onboardingState.value = OnboardingState.SYNCING

        assertEachRefused(GlobalEventRefusal.OnboardingActive, actions)
    }

    @Test
    fun actions_provisionalLocalDevice_refuseNotReady() = runTest {
        seedLocal(provisional = true)
        seedMember()
        seedAdmin()

        assertEachRefused(GlobalEventRefusal.NotReady, actions)
    }

    @Test
    fun actions_frontierUnavailable_refuseNotReady() = runTest {
        seedLocal()
        seedMember()
        seedAdmin()
        world.globalEvents.onPublish = { throw DagException.FrontierUnavailable(RoomId.GLOBAL) }

        assertEachRefused(GlobalEventRefusal.NotReady, actions)
    }

    // --- refusals about the target -------------------------------------------------------------------------

    @Test
    fun actions_unknownTarget_refuseTargetNotFound() = runTest {
        seedLocal()

        assertEachRefused(
            GlobalEventRefusal.TargetNotFound,
            listOf(
                "grantAdmin" to { service.grantAdmin(ghostAccount) },
                "revokeAdmin" to { service.revokeAdmin(ghostAccount) },
                "removeAccount" to { service.removeAccount(ghostAccount) },
                "removeDevice" to { service.removeDevice(unknownDevice) },
            ),
        )
    }

    @Test
    fun actions_ineligibleTarget_refuseTargetNotEligible() = runTest {
        seedLocal()
        seedMember()
        seedAdmin()
        seedOwner()
        seedBanned()

        assertEachRefused(
            GlobalEventRefusal.TargetNotEligible,
            listOf(
                "grantAdmin banned" to { service.grantAdmin(bannedAccount) },
                "grantAdmin already admin" to { service.grantAdmin(adminAccount) },
                "grantAdmin owner" to { service.grantAdmin(ownerAccount) },
                "revokeAdmin member" to { service.revokeAdmin(memberAccount) },
                "revokeAdmin banned" to { service.revokeAdmin(bannedAccount) },
                "removeAccount banned" to { service.removeAccount(bannedAccount) },
            ),
        )
    }

    @Test
    fun actions_onTheOwner_refuseOwnerIrrevocable() = runTest {
        seedLocal()
        seedOwner()

        assertEachRefused(
            GlobalEventRefusal.OwnerIrrevocable,
            listOf(
                "revokeAdmin" to { service.revokeAdmin(ownerAccount) },
                "removeAccount" to { service.removeAccount(ownerAccount) },
                "removeDevice" to { service.removeDevice(ownerDevice) },
            ),
        )
    }

    @Test
    fun removals_ofTheLocalAccountsOwn_refuseSelfServiceRequired() = runTest {
        seedLocal()
        seedMember()
        world.device(localAccount, siblingDevice)

        assertEachRefused(
            GlobalEventRefusal.SelfServiceRequired,
            listOf(
                "removeAccount local" to { service.removeAccount(localAccount) },
                "removeDevice sibling" to { service.removeDevice(siblingDevice) },
                "removeDevice local" to { service.removeDevice(localDevice) },
            ),
        )
    }

    @Test
    fun removeDevice_provisionalTarget_refusesNotReady() = runTest {
        seedLocal()
        seedMember(provisionalDevice = true)

        assertEachRefused(
            GlobalEventRefusal.NotReady,
            listOf("removeDevice" to { service.removeDevice(memberDevice) }),
        )
    }

    // --- publishes -----------------------------------------------------------------------------------------

    @Test
    fun grantAdmin_member_publishes() = runTest {
        seedLocal()
        seedMember()

        assertPublished(GlobalPublish.GrantAdmin(memberAccount), service.grantAdmin(memberAccount))
    }

    @Test
    fun revokeAdmin_admin_publishes() = runTest {
        seedLocal()
        seedAdmin()

        assertPublished(GlobalPublish.RemoveAdmin(adminAccount), service.revokeAdmin(adminAccount))
    }

    @Test
    fun revokeAdmin_selfStepDown_publishes() = runTest {
        seedLocal()

        assertPublished(GlobalPublish.RemoveAdmin(localAccount), service.revokeAdmin(localAccount))
    }

    @Test
    fun removeAccount_member_publishes() = runTest {
        seedLocal()
        seedMember()

        assertPublished(GlobalPublish.RemoveAccount(memberAccount, null), service.removeAccount(memberAccount))
    }

    @Test
    fun removeDevice_memberDevice_publishes() = runTest {
        seedLocal()
        seedMember()

        assertPublished(GlobalPublish.RemoveDevice(memberDevice), service.removeDevice(memberDevice))
    }

    @Test
    fun localIsAdmin_reflectsFoldStateChanges() = runTest(UnconfinedTestDispatcher()) {
        seedLocal(role = AccountRole.MEMBER)
        service.start(backgroundScope)
        advanceUntilIdle()
        assertEquals(false, service.localIsAdmin.value)

        world.account(localAccount, AccountRole.ADMIN, name = "Zoe")
        world.globalEvents.emit(IdentityStateChange.AdminGranted(localAccount))
        advanceUntilIdle()

        assertEquals(true, service.localIsAdmin.value)
        service.stop()
    }

    @Test
    fun setNetworkPolicyUrl_httpsUrl_publishesItTrimmed() = runTest {
        seedLocal()

        val outcome = service.setNetworkPolicyUrl(" https://example.org/network.toml ")

        assertEquals(Outcome.Published, outcome)
        assertEquals(
            listOf<GlobalPublish>(GlobalPublish.NetworkPolicyUrl("https://example.org/network.toml")),
            world.globalEvents.published,
        )
    }

    @Test
    fun setNetworkPolicyUrl_empty_publishesTheReturnToTheDefault() = runTest {
        seedLocal()

        assertEquals(Outcome.Published, service.setNetworkPolicyUrl(""))
        assertEquals(listOf<GlobalPublish>(GlobalPublish.NetworkPolicyUrl("")), world.globalEvents.published)
    }

    @Test
    fun setNetworkPolicyUrl_notHttps_refusesInvalidPolicyUrl() = runTest {
        seedLocal()

        val outcome = service.setNetworkPolicyUrl("http://example.org/network.toml")

        assertEquals(Outcome.Refused(GlobalEventRefusal.InvalidPolicyUrl), outcome)
        assertEquals(emptyList(), world.globalEvents.published)
    }
}
