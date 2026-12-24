package org.yapyap.orchestrator.runtime.identity


import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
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
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.AccountReach
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.NoopPresence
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

private class FakeProjector : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    val stateChangesFlow = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 64)
    override val stateChanges: Flow<IdentityStateChange> = stateChangesFlow
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) = Unit

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) = Unit
    override suspend fun publishOwnAccountDevice(invite: Invite) = Unit
    override suspend fun publishRelayedDevice(request: RecoveryRequest) = Unit
    override suspend fun publishGrantAdmin(targetAccountId: AccountId) = Unit
    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) = Unit
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) = Unit
    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) = Unit
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = Unit
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = Unit
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) = Unit
    override suspend fun publishSetPushTarget(target: PushTarget?) = Unit
    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) = Unit
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = emptyList()
    override suspend fun seedProvisionalMember(accountId: AccountId) = Unit
}
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultIdentityServiceTest {

    private val localAccount = AccountId("local-account")
    private val memberAccount = AccountId("member-account")
    private val adminAccount = AccountId("admin-account")
    private val ownerAccount = AccountId("owner-account")
    private val bannedAccount = AccountId("banned-account")
    private val ghostAccount = AccountId("ghost-account")
    private val localDevice = PeerId("local-device")
    private val memberDevice = PeerId("member-device")
    private val memberDevice2 = PeerId("member-device-2")
    private val ownerDevice = PeerId("owner-device")
    private val bannedDevice = PeerId("banned-device")

    private val seenAt = Instant.parse("2026-05-01T12:00:00Z")
    private val earlierAt = Instant.parse("2026-04-01T12:00:00Z")

    private inner class Fixture(
        orchestratorConfig: MutableStateFlow<OrchestratorConfig> = MutableStateFlow(OrchestratorConfig()),
    ) {
        val router = FakeRouter()
        val projector = FakeProjector()
        val repo = InMemoryIdentityStore()
        val metadata = FakeMetadataRepository()
        val service = DefaultIdentityService(repo, router, projector, orchestratorConfig, metadata)

        suspend fun seedLocal(role: AccountRole = AccountRole.MEMBER) {
            repo.insertLocalAccount(accountRecord(localAccount, "Zoe"), role, provisional = false)
            repo.insertLocalDevice(localAccount, dummyDevice(localDevice), provisional = false)
        }

        suspend fun seedAccount(
            account: AccountId,
            displayName: String = account.id,
            role: AccountRole = AccountRole.MEMBER,
            status: IdentityStatus = IdentityStatus.ACTIVE,
        ) {
            repo.insertPeerAccount(
                identity = accountRecord(account, displayName),
                role = role,
                status = status,
                displayName = displayName,
                provisional = false,
            )
        }

        suspend fun seedDevice(
            account: AccountId,
            device: PeerId,
            provisional: Boolean = false,
            lastSeen: Instant? = null,
        ) {
            val endpoint = TorEndpoint(onionAddress = "${device.id}.onion", port = 80)
            repo.insertPeerDevice(account, DeviceType.DESKTOP, dummyDevice(device), endpoint, provisional)
            // The router reports the latest device per account; mirror that here.
            val previous = router.reach[account]?.lastSeen
            router.reach[account] = AccountReach(listOfNotNull(previous, lastSeen).maxOrNull())
        }

        private fun accountRecord(account: AccountId, displayName: String) = AccountIdentity(
            accountId = account,
            displayName = displayName,
            signingKey = SigningPublicKey(byteArrayOf(1)),
        )

        private fun dummyDevice(id: PeerId) = DeviceIdentity(
            deviceId = id,
            signingKey = SigningPublicKey(byteArrayOf(1)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
        )
    }

    @Test
    fun accounts_emptyPreOnboarding() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.service.start(backgroundScope)

        assertTrue(fixture.service.accounts.value.isEmpty())
        assertNull(fixture.service.localAccount.value)
        fixture.service.stop()
    }

    @Test
    fun accounts_assemblesRosterSortedByDisplayName() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice, lastSeen = seenAt)
        fixture.seedAccount(adminAccount, displayName = "Mike", role = AccountRole.ADMIN)
        fixture.service.start(backgroundScope)

        val views = fixture.service.accounts.value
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
        fixture.service.stop()
    }

    @Test
    fun accounts_includesBannedRows() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(bannedAccount, displayName = "Boris", status = IdentityStatus.BANNED)
        fixture.seedDevice(bannedAccount, bannedDevice)
        // The fold cascade-bans the account's devices with the account.
        fixture.repo.tombstoneDevice(bannedDevice)
        fixture.service.start(backgroundScope)

        val banned = fixture.service.accounts.value.first { it.accountId == bannedAccount }
        assertEquals(IdentityStatus.BANNED, banned.status)
        assertEquals(IdentityStatus.BANNED, fixture.repo.getDeviceStatus(bannedDevice))
        assertEquals(listOf(bannedDevice), banned.devices.map { it.deviceId })
        assertEquals(IdentityStatus.BANNED, banned.devices.single().status)
        fixture.service.stop()
    }

    @Test
    fun availability_onlineWhenInOnlineSet() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice, lastSeen = seenAt)
        fixture.service.start(backgroundScope)
        assertEquals(AvailabilityLabel.OFFLINE, fixture.service.account(memberAccount)?.availability?.label)

        fixture.router.onlineAccountsFlow.value = setOf(memberAccount)

        assertEquals(AvailabilityLabel.ONLINE, fixture.service.account(memberAccount)?.availability?.label)
        fixture.service.stop()
    }

    @Test
    fun availability_unknownWhenNeverSeen() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice)
        fixture.service.start(backgroundScope)

        val view = fixture.service.account(memberAccount)
        assertEquals(AvailabilityLabel.UNKNOWN, view?.availability?.label)
        assertNull(view?.availability?.lastSeen)
        fixture.service.stop()
    }

    @Test
    fun availability_localAlwaysOnline() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice)
        fixture.service.start(backgroundScope)

        // The router never reports the local account — the service labels it
        // ONLINE unconditionally.
        assertTrue(fixture.router.onlineAccountsFlow.value.isEmpty())
        assertEquals(AvailabilityLabel.ONLINE, fixture.service.localAccount.value?.availability?.label)
        fixture.service.stop()
    }

    @Test
    fun availability_lastSeenComesFromAccountReach() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice, lastSeen = earlierAt)
        fixture.seedDevice(memberAccount, memberDevice2, lastSeen = seenAt)
        fixture.service.start(backgroundScope)

        val view = fixture.service.account(memberAccount)
        assertEquals(AvailabilityLabel.OFFLINE, view?.availability?.label)
        assertEquals(seenAt, view?.availability?.lastSeen)
        assertEquals(listOf(memberDevice, memberDevice2), view?.devices?.map { it.deviceId })
        fixture.service.stop()
    }

    @Test
    fun devices_provisionalFlagSurfaces() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice, provisional = true)
        fixture.service.start(backgroundScope)

        val view = fixture.service.account(memberAccount)
        assertEquals(true, view?.devices?.single()?.provisional)
        assertEquals(AvailabilityLabel.UNKNOWN, view?.availability?.label)
        fixture.service.stop()
    }

    @Test
    fun refresh_onStateChanges() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.service.start(backgroundScope)
        assertEquals(1, fixture.service.accounts.value.size)

        fixture.seedAccount(memberAccount, displayName = "Amy")
        fixture.seedDevice(memberAccount, memberDevice)
        fixture.projector.stateChangesFlow.emit(IdentityStateChange.AccountAdded(memberAccount))

        assertEquals(2, fixture.service.accounts.value.size)
        assertEquals(
            listOf(memberAccount),
            fixture.service.accounts.value.filter { !it.isLocal }.map { it.accountId },
        )
        fixture.service.stop()
    }

    @Test
    fun refresh_onTickerInterval() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture(
            orchestratorConfig = MutableStateFlow(OrchestratorConfig(identityRefreshInterval = 5.seconds)),
        )
        fixture.seedLocal()
        fixture.service.start(backgroundScope)
        assertEquals(1, fixture.service.accounts.value.size)

        // No stateChanges emission and no presence flip — the ticker alone
        // picks up the new row, proving the configured interval drives it.
        fixture.seedAccount(memberAccount, displayName = "Amy")
        advanceTimeBy(6.seconds)

        assertEquals(2, fixture.service.accounts.value.size)
        fixture.service.stop()
    }

    @Test
    fun account_unknownReturnsNull() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.service.start(backgroundScope)

        assertNull(fixture.service.account(ghostAccount))
        fixture.service.stop()
    }

    @Test
    fun account_resolvesBannedAuthor() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedLocal()
        fixture.seedAccount(ownerAccount, displayName = "Otto", role = AccountRole.OWNER)
        fixture.seedDevice(ownerAccount, ownerDevice, lastSeen = seenAt)
        fixture.seedAccount(bannedAccount, displayName = "Boris", status = IdentityStatus.BANNED)
        fixture.seedDevice(bannedAccount, bannedDevice)
        fixture.service.start(backgroundScope)

        // Message rendering needs banned authors resolvable — tombstones keep rows.
        val banned = fixture.service.account(bannedAccount)
        assertEquals(IdentityStatus.BANNED, banned?.status)
        assertEquals("Boris", banned?.displayName)
        val owner = fixture.service.account(ownerAccount)
        assertEquals(AccountRole.OWNER, owner?.role)
        fixture.service.stop()
    }

    @Test
    fun profile_assemblesNameFieldsAndImages() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedAccount(memberAccount, displayName = "Amy")
        val subject = MetadataSubject.Account(memberAccount)
        val avatarFile = FileId("a".repeat(64))
        val bgFile = FileId("b".repeat(64))
        fixture.metadata.replace(
            subject,
            RoomId.GLOBAL,
            listOf(MetadataEntry("bio", "hello"), MetadataEntry("city", "Oslo")),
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
            fixture.service.profile(memberAccount),
        )
    }

    @Test
    fun profile_accountWithoutMetadata_hasNameOnly() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        fixture.seedAccount(memberAccount, displayName = "Amy")

        assertEquals(
            AccountProfile(memberAccount, "Amy", emptyMap(), null, null),
            fixture.service.profile(memberAccount)
        )
    }

    @Test
    fun profile_unknownAccount_returnsNull() = runTest(UnconfinedTestDispatcher()) {
        assertNull(Fixture().service.profile(ghostAccount))
    }

    @Test
    fun profileChanges_mapsMetadataChangesOnly() = runTest(UnconfinedTestDispatcher()) {
        val fixture = Fixture()
        val seen = mutableListOf<AccountId>()
        backgroundScope.launch { fixture.service.profileChanges.collect { seen += it } }

        fixture.projector.stateChangesFlow.emit(IdentityStateChange.AccountAdded(memberAccount))
        fixture.projector.stateChangesFlow.emit(IdentityStateChange.AccountMetadataChanged(adminAccount))

        assertEquals(listOf(adminAccount), seen)
    }
}
