package org.yapyap.orchestrator.runtime.account


import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.identity.IdentityProvisioning
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.ProfileImageImporter
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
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
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.fileIdOfName
import org.yapyap.testfixtures.testFileAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

private class RecordingProjector : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    override val stateChanges: Flow<IdentityStateChange> = emptyFlow()
    val removedDevices = mutableListOf<PeerId>()
    val removedAccounts = mutableListOf<AccountId>()
    val removedSuccessors = mutableListOf<AccountId?>()
    var frontierUnavailable = false
    var survivors: List<PeerId> = emptyList()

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
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) {
        if (frontierUnavailable) throw DagException.FrontierUnavailable(RoomId.GLOBAL)
        removedAccounts += targetAccountId
        removedSuccessors += successorAccountId
    }

    val published = mutableListOf<Pair<List<MetadataEntry>, List<MediaEntry>>>()

    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) {
        if (frontierUnavailable) throw DagException.FrontierUnavailable(RoomId.GLOBAL)
        published += entries to media
    }
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = Unit
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = Unit
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) = Unit
    override suspend fun publishSetPushTarget(target: PushTarget?) = Unit
    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) {
        if (frontierUnavailable) throw DagException.FrontierUnavailable(RoomId.GLOBAL)
        removedDevices += targetDeviceId
    }

    override suspend fun seedProvisionalMember(accountId: AccountId) = Unit

    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = survivors
}

private class FakeProvisioning : IdentityProvisioning {
    var recoveryKeyValid = false

    override suspend fun createNewDeviceIdentity(): DeviceIdentity = error("not used")
    override suspend fun createNewAccountIdentity(
        displayName: String,
        role: AccountRole,
    ): AccountIdentity = error("not used")

    override suspend fun createPlaceholderAccountIdentity(): AccountIdentity = error("not used")
    override suspend fun exportLocalAccountRecoveryKey(): String = error("not used")
    override suspend fun verifyRecoveryKey(recoveryKey: String): Boolean = recoveryKeyValid
    override suspend fun importLocalAccountFromRecovery(recoveryKey: String): AccountIdentity =
        error("not used")

    override suspend fun provisionPendingSignedPreKey(): LocalSignedPreKey = error("not used")
}


class DefaultAccountServiceTest {

    private val localAccount = AccountId("local-account")
    private val otherAccount = AccountId("other-account")
    private val successorAccount = AccountId("successor-account")
    private val localDevice = PeerId("local-device")
    private val siblingDevice = PeerId("sibling-device")
    private val successorDevice = PeerId("successor-device")
    private val strangerDevice = PeerId("stranger-device")
    private val unknownDevice = PeerId("unknown-device")

    private inner class Fixture(owner: Boolean = false) {
        val projector = RecordingProjector()
        val resolver = FakeIdentityResolver(
            localAccountId = localAccount,
            localDeviceId = localDevice,
            accountByDevice = mapOf(
                localDevice to localAccount,
                siblingDevice to localAccount,
                strangerDevice to otherAccount,
            ),
            localOwner = owner,
        )
        val repo = InMemoryIdentityStore()
        val provisioning = FakeProvisioning()
        val onboardingState = MutableStateFlow(OnboardingState.IDLE)

        // Device→account bindings and the owner flag are stubbed on [resolver]; rows come from [repo].
        private val reader = object : IdentityReader by repo {
            override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
                resolver.getAccountIdForDevice(deviceId)

            override suspend fun isLocalAccountOwner(): Boolean = resolver.isLocalAccountOwner()
        }
        val metadata = FakeMetadataRepository()
        val attachments = RecordingOutgoingAttachments()
        val smallFileMaxBytes = MutableStateFlow(1000L)
        val orchestratorConfig = MutableStateFlow(OrchestratorConfig())

        /** Sizes of the pickable sources; a path absent here is unreadable. */
        val sourceSizes = mutableMapOf<String, Long>()
        private val fileAccess = object : FileAccess by testFileAccess() {
            override suspend fun size(source: FileSource): Long? =
                sourceSizes[(source as FileSource.LocalPath).path.name]
        }
        val service = DefaultAccountService(
            projector, resolver, reader, provisioning, onboardingState,
            metadata, ProfileImageImporter(attachments, fileAccess, smallFileMaxBytes), orchestratorConfig,
        )

        fun image(name: String, mimeType: String? = "image/png", size: Long? = 10L): ProfileImageChange.Replace {
            if (size != null) sourceSizes[name] = size
            return ProfileImageChange.Replace(
                PickedFile(
                    name,
                    mimeType,
                    FileSource.LocalPath(Path("/pics/$name")),
                    keepCopy = true,
                    mediaSize = MediaSize(8, 6)
                ),
            )
        }

        suspend fun seedCommittedMedia(vararg entries: Pair<String, MediaRef>) {
            val subject = MetadataSubject.Account(localAccount)
            metadata.replace(
                subject,
                RoomId.GLOBAL,
                emptyList(),
                entries.map { (key, ref) -> StoredMediaRef(subject, RoomId.GLOBAL, key, ref) })
        }

        suspend fun seedLocal(provisional: Boolean) {
            repo.insertLocalDevice(localAccount, dummyDevice(localDevice), provisional)
        }

        suspend fun seedSibling(provisional: Boolean, deviceType: DeviceType = DeviceType.DESKTOP) {
            repo.insertPeerDevice(
                localAccount,
                deviceType,
                dummyDevice(siblingDevice),
                TorEndpoint(onionAddress = "sibling.onion", port = 80),
                provisional,
            )
        }

        suspend fun seedAccount(
            account: AccountId,
            device: PeerId,
            provisional: Boolean = false,
            withDevice: Boolean = true,
        ) {
            repo.insertPeerAccount(
                identity = AccountIdentity(
                    accountId = account,
                    displayName = account.id,
                    signingKey = SigningPublicKey(byteArrayOf(1)),
                ),
                role = AccountRole.MEMBER,
                status = IdentityStatus.ACTIVE,
                displayName = account.id,
                provisional = provisional,
            )
            if (withDevice) {
                repo.insertPeerDevice(
                    account,
                    DeviceType.DESKTOP,
                    dummyDevice(device),
                    TorEndpoint(onionAddress = "${device.id}.onion", port = 80),
                    provisional,
                )
            }
        }

        private fun dummyDevice(id: PeerId) = DeviceIdentity(
            deviceId = id,
            signingKey = SigningPublicKey(byteArrayOf(1)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
        )
    }

    @Test
    fun removeOwnDevice_sibling_publishes() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = false)

        val outcome = fixture.service.removeOwnDevice(siblingDevice)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(siblingDevice), fixture.projector.removedDevices)
    }

    @Test
    fun removeOwnDevice_unknownDevice_refusesTargetNotFound() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeOwnDevice(unknownDevice)

        assertEquals(Outcome.Refused(GlobalEventRefusal.TargetNotFound), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnDevice_strangerDevice_refusesNotOwnDevice() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeOwnDevice(strangerDevice)

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotOwnDevice), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnDevice_localDevice_delegatesToRemoveThisDevice() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = false)

        val outcome = fixture.service.removeOwnDevice(localDevice)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(localDevice), fixture.projector.removedDevices)
    }

    @Test
    fun removeOwnDevice_provisionalTarget_refusesNotReady() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = true)

        val outcome = fixture.service.removeOwnDevice(siblingDevice)

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnDevice_frontierUnavailable_refusesNotReady() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = false)
        fixture.projector.frontierUnavailable = true

        val outcome = fixture.service.removeOwnDevice(siblingDevice)

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnDevice_whileSyncing_refusesOnboardingActive() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = false)
        fixture.onboardingState.value = OnboardingState.SYNCING

        val outcome = fixture.service.removeOwnDevice(siblingDevice)

        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeThisDevice_publishes() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = false)

        val outcome = fixture.service.removeThisDevice()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(localDevice), fixture.projector.removedDevices)
    }

    @Test
    fun removeThisDevice_provisionalLocal_refusesNotReady() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = true)

        val outcome = fixture.service.removeThisDevice()

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeThisDevice_whileAwaitingIntro_refusesOnboardingActive() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.onboardingState.value = OnboardingState.AWAITING_INTRO

        val outcome = fixture.service.removeThisDevice()

        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnAccount_publishes() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeOwnAccount()

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(localAccount), fixture.projector.removedAccounts)
    }

    @Test
    fun removeOwnAccount_provisionalLocal_refusesNotReady() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = true)

        val outcome = fixture.service.removeOwnAccount()

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun removeOwnAccount_whileSyncing_refusesOnboardingActive() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.onboardingState.value = OnboardingState.SYNCING

        val outcome = fixture.service.removeOwnAccount()

        assertEquals(Outcome.Refused(GlobalEventRefusal.OnboardingActive), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun removeThisDevice_lastDeviceWithoutKey_refusesRecoveryKeyRequired() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeThisDevice()

        assertEquals(Outcome.Refused(GlobalEventRefusal.RecoveryKeyRequired), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeThisDevice_lastDeviceWithValidKey_publishes() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.provisioning.recoveryKeyValid = true

        val outcome = fixture.service.removeThisDevice(recoveryKey = "YYR1.valid.key")

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(localDevice), fixture.projector.removedDevices)
    }

    @Test
    fun removeThisDevice_lastDeviceWithInvalidKey_refusesRecoveryKeyRequired() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeThisDevice(recoveryKey = "not-a-key")

        assertEquals(Outcome.Refused(GlobalEventRefusal.RecoveryKeyRequired), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnDevice_lastConfirmedDeviceWithoutKey_refusesRecoveryKeyRequired() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = true)
        fixture.seedSibling(provisional = false)

        val outcome = fixture.service.removeOwnDevice(siblingDevice)

        assertEquals(Outcome.Refused(GlobalEventRefusal.RecoveryKeyRequired), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeThisDevice_onlySiblingIsARelay_refusesRecoveryKeyRequired() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedSibling(provisional = false, deviceType = DeviceType.HEADLESS)

        val outcome = fixture.service.removeThisDevice()

        assertEquals(Outcome.Refused(GlobalEventRefusal.RecoveryKeyRequired), outcome)
        assertTrue(fixture.projector.removedDevices.isEmpty())
    }

    @Test
    fun removeOwnAccount_ownerWithoutSuccessor_refusesInvalidSuccessor() = runTest {
        val fixture = Fixture(owner = true)
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeOwnAccount()

        assertEquals(Outcome.Refused(GlobalEventRefusal.InvalidSuccessor), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun removeOwnAccount_ownerWithSelfSuccessor_refusesInvalidSuccessor() = runTest {
        val fixture = Fixture(owner = true)
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeOwnAccount(localAccount)

        assertEquals(Outcome.Refused(GlobalEventRefusal.InvalidSuccessor), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun removeOwnAccount_ownerWithUnknownSuccessor_refusesInvalidSuccessor() = runTest {
        val fixture = Fixture(owner = true)
        fixture.seedLocal(provisional = false)

        val outcome = fixture.service.removeOwnAccount(AccountId("ghost-account"))

        assertEquals(Outcome.Refused(GlobalEventRefusal.InvalidSuccessor), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun removeOwnAccount_ownerWithDeviceLessSuccessor_refusesInvalidSuccessor() = runTest {
        val fixture = Fixture(owner = true)
        fixture.seedLocal(provisional = false)
        fixture.seedAccount(successorAccount, successorDevice, withDevice = false)

        val outcome = fixture.service.removeOwnAccount(successorAccount)

        assertEquals(Outcome.Refused(GlobalEventRefusal.InvalidSuccessor), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun removeOwnAccount_ownerWithValidSuccessor_publishesHandover() = runTest {
        val fixture = Fixture(owner = true)
        fixture.seedLocal(provisional = false)
        fixture.seedAccount(successorAccount, successorDevice)

        val outcome = fixture.service.removeOwnAccount(successorAccount)

        assertEquals(Outcome.Published, outcome)
        assertEquals(listOf(localAccount), fixture.projector.removedAccounts)
        assertEquals(listOf<AccountId?>(successorAccount), fixture.projector.removedSuccessors)
    }

    @Test
    fun removeOwnAccount_nonOwnerWithSuccessor_refusesInvalidSuccessor() = runTest {
        val fixture = Fixture()
        fixture.seedLocal(provisional = false)
        fixture.seedAccount(successorAccount, successorDevice)

        val outcome = fixture.service.removeOwnAccount(successorAccount)

        assertEquals(Outcome.Refused(GlobalEventRefusal.InvalidSuccessor), outcome)
        assertTrue(fixture.projector.removedAccounts.isEmpty())
    }

    @Test
    fun devicesAddedBy_delegatesToProjector() = runTest {
        val fixture = Fixture()
        fixture.projector.survivors = listOf(siblingDevice)

        assertEquals(listOf(siblingDevice), fixture.service.devicesAddedBy(localDevice))
    }

    private fun update(
        displayName: String = "Zoe",
        fields: Map<String, String> = emptyMap(),
        avatar: ProfileImageChange = ProfileImageChange.Keep,
        background: ProfileImageChange = ProfileImageChange.Keep,
    ) = ProfileUpdate(displayName, fields, avatar, background)

    private fun refusedWith(reason: ProfileUpdateRefusal) = Outcome.Refused(reason)

    private val oldAvatar = MediaRef(fileIdOfName("old-avatar"), "image/png", 5L, null)
    private val oldBackground = MediaRef(fileIdOfName("old-bg"), "image/jpeg", 6L, null)
    private val coldRef = MediaRef(fileIdOfName("cold"), "image/png", 7L, null)

    @Test
    fun updateProfile_duringOnboarding_refusesNotReady() = runTest {
        val fixture = Fixture()
        fixture.onboardingState.value = OnboardingState.AWAITING_INTRO

        assertEquals(refusedWith(ProfileUpdateRefusal.NotReady), fixture.service.updateProfile(update()))
        assertTrue(fixture.projector.published.isEmpty())
    }

    @Test
    fun updateProfile_blankName_refusesInvalidName() = runTest {
        val fixture = Fixture()

        assertEquals(
            refusedWith(ProfileUpdateRefusal.InvalidName),
            fixture.service.updateProfile(update(displayName = " "))
        )
        assertTrue(fixture.projector.published.isEmpty())
    }

    @Test
    fun updateProfile_overlongName_refusesInvalidName() = runTest {
        val fixture = Fixture()

        val result = fixture.service.updateProfile(update(displayName = "x".repeat(65)))

        assertEquals(refusedWith(ProfileUpdateRefusal.InvalidName), result)
    }

    @Test
    fun updateProfile_badFieldKey_refusesInvalidFieldKey() = runTest {
        val fixture = Fixture()

        val result = fixture.service.updateProfile(update(fields = mapOf("Bad Key" to "v")))

        assertEquals(refusedWith(ProfileUpdateRefusal.InvalidFieldKey), result)
    }

    @Test
    fun updateProfile_fieldKeyName_refusesInvalidFieldKey() = runTest {
        val fixture = Fixture()

        val result = fixture.service.updateProfile(update(fields = mapOf("name" to "Other")))

        assertEquals(refusedWith(ProfileUpdateRefusal.InvalidFieldKey), result)
    }

    @Test
    fun updateProfile_fieldsOverBudget_refusesFieldsOverBudget() = runTest {
        val fixture = Fixture()
        fixture.orchestratorConfig.value = OrchestratorConfig(metadataBudgetBytes = 20)

        val result = fixture.service.updateProfile(update(fields = mapOf("bio" to "x".repeat(40))))

        assertEquals(refusedWith(ProfileUpdateRefusal.FieldsOverBudget), result)
        assertTrue(fixture.projector.published.isEmpty())
    }

    @Test
    fun updateProfile_fieldsExactlyAtBudgetWithLongName_publishes() = runTest {
        val fixture = Fixture()
        fixture.orchestratorConfig.value = OrchestratorConfig(metadataBudgetBytes = 20)

        val result =
            fixture.service.updateProfile(update(displayName = "é".repeat(64), fields = mapOf("bio" to "x".repeat(17))))

        assertEquals(Outcome.Published, result)
    }

    @Test
    fun updateProfile_svgMime_refusesImageUnreadable() = runTest {
        val fixture = Fixture()

        val result = fixture.service.updateProfile(update(avatar = fixture.image("a.svg", mimeType = "image/svg+xml")))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)), result)
        assertTrue(fixture.attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_nonImageMime_refusesImageUnreadable() = runTest {
        val fixture = Fixture()

        val result =
            fixture.service.updateProfile(update(avatar = fixture.image("a.pdf", mimeType = "application/pdf")))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)), result)
        assertTrue(fixture.attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_unreadableSource_refusesImageUnreadable() = runTest {
        val fixture = Fixture()

        val result = fixture.service.updateProfile(update(avatar = fixture.image("gone.png", size = null)))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)), result)
    }

    @Test
    fun updateProfile_imageOverSmallFileLimit_refusesImageTooLarge() = runTest {
        val fixture = Fixture()

        val result = fixture.service.updateProfile(update(avatar = fixture.image("big.png", size = 1001L)))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.TooLarge)), result)
        assertTrue(fixture.attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_importRefusals_mapToProfileRefusals() = runTest {
        val fixture = Fixture()
        val avatar = fixture.image("a.png")

        fixture.attachments.refusal = SendRefusal.NoSpace
        assertEquals(
            refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.NoSpace)),
            fixture.service.updateProfile(update(avatar = avatar))
        )
        fixture.attachments.refusal = SendRefusal.FileUnreadable
        assertEquals(
            refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)),
            fixture.service.updateProfile(update(avatar = avatar))
        )
        fixture.attachments.refusal = SendRefusal.SendFailed
        assertEquals(
            refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)),
            fixture.service.updateProfile(update(avatar = avatar))
        )
        assertTrue(fixture.projector.published.isEmpty())
    }

    @Test
    fun updateProfile_keep_keepsCommittedMediaAndPublishesNameFirst() = runTest {
        val fixture = Fixture()
        fixture.seedCommittedMedia("avatar" to oldAvatar, "bg" to oldBackground, "banner" to coldRef)

        val result = fixture.service.updateProfile(update(fields = mapOf("bio" to "hi")))

        assertEquals(Outcome.Published, result)
        val (entries, media) = fixture.projector.published.single()
        assertEquals(listOf(MetadataEntry("name", "Zoe"), MetadataEntry("bio", "hi")), entries)
        assertEquals(
            setOf(MediaEntry("avatar", oldAvatar), MediaEntry("bg", oldBackground), MediaEntry("banner", coldRef)),
            media.toSet(),
        )
        assertTrue(fixture.attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_remove_dropsOnlyThatImage() = runTest {
        val fixture = Fixture()
        fixture.seedCommittedMedia("avatar" to oldAvatar, "bg" to oldBackground, "banner" to coldRef)

        fixture.service.updateProfile(update(avatar = ProfileImageChange.Remove))

        val media = fixture.projector.published.single().second
        assertEquals(setOf(MediaEntry("bg", oldBackground), MediaEntry("banner", coldRef)), media.toSet())
    }

    @Test
    fun updateProfile_replace_publishesPreparedRefAndConfirms() = runTest {
        val fixture = Fixture()
        fixture.seedCommittedMedia("avatar" to oldAvatar, "bg" to oldBackground)

        val result = fixture.service.updateProfile(update(avatar = fixture.image("new.png")))

        assertEquals(Outcome.Published, result)
        val media = fixture.projector.published.single().second
        assertEquals(
            setOf(
                MediaEntry("avatar", MediaRef(fileIdOfName("new.png"), "image/png", 100L, MediaSize(8, 6))),
                MediaEntry("bg", oldBackground),
            ),
            media.toSet(),
        )
        assertEquals(listOf(fileIdOfName("new.png")), fixture.attachments.confirmed.map { it.fileId })
        assertTrue(fixture.attachments.released.isEmpty())
    }

    @Test
    fun updateProfile_frontierUnavailable_releasesAndRefusesNotReady() = runTest {
        val fixture = Fixture()
        fixture.projector.frontierUnavailable = true

        val result = fixture.service.updateProfile(update(avatar = fixture.image("new.png")))

        assertEquals(refusedWith(ProfileUpdateRefusal.NotReady), result)
        assertEquals(listOf(fileIdOfName("new.png")), fixture.attachments.released.map { it.fileId })
        assertTrue(fixture.attachments.confirmed.isEmpty())
    }

    @Test
    fun updateProfile_noImagesAndNothingCommitted_publishesEmptyMedia() = runTest {
        val fixture = Fixture()

        fixture.service.updateProfile(update())

        assertEquals(emptyList(), fixture.projector.published.single().second)
    }
}
