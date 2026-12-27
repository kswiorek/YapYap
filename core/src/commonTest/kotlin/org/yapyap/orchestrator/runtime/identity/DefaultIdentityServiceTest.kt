package org.yapyap.orchestrator.runtime.identity


import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.routing.router.AccountReach
import org.yapyap.testfixtures.NoopPresence
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private class FakeRouter : NoopPresence() {
    val onlineAccountsFlow = MutableStateFlow<Set<AccountId>>(emptySet())
    override val onlineAccounts: Flow<Set<AccountId>> = onlineAccountsFlow

    val reach = mutableMapOf<AccountId, AccountReach>()
    override suspend fun accountReach(accounts: Collection<AccountId>): Map<AccountId, AccountReach> =
        accounts.associateWith { reach[it] ?: AccountReach(lastSeen = null) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultIdentityServiceTest {

    private val memberAccount = AccountId("member-account")
    private val adminAccount = AccountId("admin-account")
    private val ownerAccount = AccountId("owner-account")
    private val bannedAccount = AccountId("banned-account")
    private val ghostAccount = AccountId("ghost-account")
    private val memberDevice = PeerId("member-device")
    private val memberDevice2 = PeerId("member-device-2")
    private val ownerDevice = PeerId("owner-device")
    private val bannedDevice = PeerId("banned-device")

    private val seenAt = Instant.parse("2026-05-01T12:00:00Z")
    private val earlierAt = Instant.parse("2026-04-01T12:00:00Z")

    private val world = ServiceWorld()
    private val router = FakeRouter()
    private val config = MutableStateFlow(OrchestratorConfig())
    private val service = DefaultIdentityService(
        world.stores.identity, router, world.globalEvents, config, world.stores.metadata,
    )

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun seedAccount(
        account: AccountId,
        displayName: String = account.id,
        role: AccountRole = AccountRole.MEMBER,
        status: IdentityStatus = IdentityStatus.ACTIVE,
    ) = world.account(account, role, status, displayName)

    private suspend fun seedDevice(
        account: AccountId,
        device: PeerId,
        provisional: Boolean = false,
        lastSeen: Instant? = null,
    ) {
        world.device(account, device, provisional = provisional)
        // The router reports the latest device per account; mirror that here.
        val previous = router.reach[account]?.lastSeen
        router.reach[account] = AccountReach(listOfNotNull(previous, lastSeen).maxOrNull())
    }

    @Test
    fun accounts_emptyPreOnboarding() = runTest(UnconfinedTestDispatcher()) {
        service.start(backgroundScope)

        assertTrue(service.accounts.value.isEmpty())
        assertNull(service.localAccount.value)
        service.stop()
    }

    @Test
    fun accounts_assemblesRosterSortedByDisplayName() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice, lastSeen = seenAt)
        seedAccount(adminAccount, displayName = "Mike", role = AccountRole.ADMIN)
        service.start(backgroundScope)

        val views = service.accounts.value
        assertEquals(listOf("Amy", "Mike", "Zoe"), views.map { it.displayName })
        assertEquals(
            AccountView(
                accountId = memberAccount,
                displayName = "Amy",
                role = AccountRole.MEMBER,
                status = IdentityStatus.ACTIVE,
                isLocal = false,
                availability = AccountAvailability(AvailabilityLabel.OFFLINE, seenAt),
                devices = listOf(
                    DeviceView(
                        deviceId = memberDevice,
                        torEndpoint = TorEndpoint("member-device.onion", 80),
                        deviceType = DeviceType.DESKTOP,
                        status = IdentityStatus.ACTIVE,
                        isLocal = false,
                        provisional = false,
                        offeredIceServerUrls = emptyList(),
                    ),
                ),
            ),
            views.first { it.accountId == memberAccount },
        )
        service.stop()
    }

    @Test
    fun accounts_includesBannedRows() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(bannedAccount, displayName = "Boris", status = IdentityStatus.BANNED)
        seedDevice(bannedAccount, bannedDevice)
        // The fold cascade-bans the account's devices with the account.
        world.stores.identity.tombstoneDevice(bannedDevice)
        service.start(backgroundScope)

        val banned = service.accounts.value.first { it.accountId == bannedAccount }
        assertEquals(IdentityStatus.BANNED, banned.status)
        assertEquals(IdentityStatus.BANNED, world.stores.identity.getDeviceStatus(bannedDevice))
        assertEquals(listOf(bannedDevice), banned.devices.map { it.deviceId })
        assertEquals(IdentityStatus.BANNED, banned.devices.single().status)
        service.stop()
    }

    @Test
    fun availability_onlineWhenInOnlineSet() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice, lastSeen = seenAt)
        service.start(backgroundScope)
        assertEquals(AvailabilityLabel.OFFLINE, service.account(memberAccount)?.availability?.label)

        router.onlineAccountsFlow.value = setOf(memberAccount)

        assertEquals(AvailabilityLabel.ONLINE, service.account(memberAccount)?.availability?.label)
        service.stop()
    }

    @Test
    fun availability_unknownWhenNeverSeen() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice)
        service.start(backgroundScope)

        val view = service.account(memberAccount)
        assertEquals(AvailabilityLabel.UNKNOWN, view?.availability?.label)
        assertNull(view?.availability?.lastSeen)
        service.stop()
    }

    @Test
    fun availability_localAlwaysOnline() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice)
        service.start(backgroundScope)

        // The router never reports the local account — the service labels it
        // ONLINE unconditionally.
        assertTrue(router.onlineAccountsFlow.value.isEmpty())
        assertEquals(AvailabilityLabel.ONLINE, service.localAccount.value?.availability?.label)
        service.stop()
    }

    @Test
    fun availability_lastSeenComesFromAccountReach() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice, lastSeen = earlierAt)
        seedDevice(memberAccount, memberDevice2, lastSeen = seenAt)
        service.start(backgroundScope)

        val view = service.account(memberAccount)
        assertEquals(AvailabilityLabel.OFFLINE, view?.availability?.label)
        assertEquals(seenAt, view?.availability?.lastSeen)
        assertEquals(listOf(memberDevice, memberDevice2), view?.devices?.map { it.deviceId })
        service.stop()
    }

    @Test
    fun devices_provisionalFlagSurfaces() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice, provisional = true)
        service.start(backgroundScope)

        val view = service.account(memberAccount)
        assertEquals(true, view?.devices?.single()?.provisional)
        assertEquals(AvailabilityLabel.UNKNOWN, view?.availability?.label)
        service.stop()
    }

    @Test
    fun refresh_onStateChanges() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        service.start(backgroundScope)
        assertEquals(1, service.accounts.value.size)

        seedAccount(memberAccount, displayName = "Amy")
        seedDevice(memberAccount, memberDevice)
        world.globalEvents.emit(IdentityStateChange.AccountAdded(memberAccount))

        assertEquals(2, service.accounts.value.size)
        assertEquals(
            listOf(memberAccount),
            service.accounts.value.filter { !it.isLocal }.map { it.accountId },
        )
        service.stop()
    }

    @Test
    fun refresh_onTickerInterval() = runTest(UnconfinedTestDispatcher()) {
        config.value = OrchestratorConfig(identityRefreshInterval = 5.seconds)
        world.local()
        service.start(backgroundScope)
        assertEquals(1, service.accounts.value.size)

        // No stateChanges emission and no presence flip — the ticker alone
        // picks up the new row, proving the configured interval drives it.
        seedAccount(memberAccount, displayName = "Amy")
        advanceTimeBy(6.seconds)

        assertEquals(2, service.accounts.value.size)
        service.stop()
    }

    @Test
    fun account_unknownReturnsNull() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        service.start(backgroundScope)

        assertNull(service.account(ghostAccount))
        service.stop()
    }

    @Test
    fun account_resolvesBannedAuthor() = runTest(UnconfinedTestDispatcher()) {
        world.local()
        seedAccount(ownerAccount, displayName = "Otto", role = AccountRole.OWNER)
        seedDevice(ownerAccount, ownerDevice, lastSeen = seenAt)
        seedAccount(bannedAccount, displayName = "Boris", status = IdentityStatus.BANNED)
        seedDevice(bannedAccount, bannedDevice)
        service.start(backgroundScope)

        // Message rendering needs banned authors resolvable — tombstones keep rows.
        val banned = service.account(bannedAccount)
        assertEquals(IdentityStatus.BANNED, banned?.status)
        assertEquals("Boris", banned?.displayName)
        val owner = service.account(ownerAccount)
        assertEquals(AccountRole.OWNER, owner?.role)
        service.stop()
    }

    @Test
    fun profile_assemblesNameFieldsAndImages() = runTest(UnconfinedTestDispatcher()) {
        seedAccount(memberAccount, displayName = "Amy")
        val subject = MetadataSubject.Account(memberAccount)
        val avatarFile = FileId("a".repeat(64))
        val bgFile = FileId("b".repeat(64))
        world.metadata(
            subject,
            RoomId.GLOBAL,
            mapOf("bio" to "hello", "city" to "Oslo"),
            listOf(
                StoredMediaRef(
                    subject,
                    RoomId.GLOBAL,
                    "avatar",
                    MediaRef(avatarFile, "image/png", 10L, MediaSize(64, 48))
                ),
                StoredMediaRef(subject, RoomId.GLOBAL, "bg", MediaRef(bgFile, "image/jpeg", 20L, null)),
                StoredMediaRef(subject, RoomId.GLOBAL, "banner", MediaRef(bgFile, "image/jpeg", 20L, null)),
            ),
        )

        assertEquals(
            AccountProfile(
                accountId = memberAccount,
                displayName = "Amy",
                fields = mapOf("bio" to "hello", "city" to "Oslo"),
                avatar = ProfileImage(avatarFile, "image/png", 10L, MediaSize(64, 48)),
                background = ProfileImage(bgFile, "image/jpeg", 20L, null),
            ),
            service.profile(memberAccount),
        )
    }

    @Test
    fun profile_accountWithoutMetadata_hasNameOnly() = runTest(UnconfinedTestDispatcher()) {
        seedAccount(memberAccount, displayName = "Amy")

        assertEquals(
            AccountProfile(memberAccount, "Amy", emptyMap(), null, null),
            service.profile(memberAccount)
        )
    }

    @Test
    fun profile_unknownAccount_returnsNull() = runTest(UnconfinedTestDispatcher()) {
        assertNull(service.profile(ghostAccount))
    }

    @Test
    fun profileChanges_mapsMetadataChangesOnly() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<AccountId>()
        backgroundScope.launch { service.profileChanges.collect { seen += it } }

        world.globalEvents.emit(IdentityStateChange.AccountAdded(memberAccount))
        world.globalEvents.emit(IdentityStateChange.AccountMetadataChanged(adminAccount))

        assertEquals(listOf(adminAccount), seen)
    }
}
