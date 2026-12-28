package org.yapyap.orchestrator.runtime.account

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.identity.IdentityProvisioning
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.ProfileImageImporter
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.testfixtures.GlobalPublish
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.fileIdOfName
import org.yapyap.testfixtures.testFileAccess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    private val otherAccount = AccountId("other-account")
    private val successorAccount = AccountId("successor-account")
    private val siblingDevice = PeerId("sibling-device")
    private val successorDevice = PeerId("successor-device")
    private val strangerDevice = PeerId("stranger-device")
    private val unknownDevice = PeerId("unknown-device")

    private val world = ServiceWorld()
    private val localAccount = world.localAccount
    private val localDevice = world.localDevice
    private val provisioning = FakeProvisioning()
    private val onboardingState = MutableStateFlow(OnboardingState.IDLE)
    private val attachments = RecordingOutgoingAttachments()
    private val orchestratorConfig = MutableStateFlow(OrchestratorConfig())

    /** Sizes of the pickable sources; a path absent here is unreadable. */
    private val sourceSizes = mutableMapOf<String, Long>()
    private val fileAccess = object : FileAccess by testFileAccess() {
        override suspend fun size(source: FileSource): Long? =
            sourceSizes[(source as FileSource.LocalPath).path.name]
    }
    private val service = DefaultAccountService(
        world.globalEvents, world.identities, world.stores.identity, provisioning, onboardingState,
        world.stores.metadata, ProfileImageImporter(attachments, fileAccess, MutableStateFlow(1000L)),
        orchestratorConfig,
    )

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun seedLocal(provisional: Boolean = false, owner: Boolean = false) =
        world.local(if (owner) AccountRole.OWNER else AccountRole.MEMBER, provisional)

    private suspend fun seedSibling(provisional: Boolean = false, deviceType: DeviceType = DeviceType.DESKTOP) =
        world.device(localAccount, siblingDevice, deviceType, provisional)

    private suspend fun seedAccount(account: AccountId, device: PeerId?) {
        world.account(account)
        if (device != null) world.device(account, device)
    }

    private fun published() = world.globalEvents.published

    private fun removedDevices() = world.globalEvents.publishedOf<GlobalPublish.RemoveDevice>().map { it.target }

    private fun assertRefused(refusal: GlobalEventRefusal, outcome: Outcome<GlobalEventRefusal>, case: String? = null) {
        assertEquals(Outcome.Refused(refusal), outcome, case)
        assertEquals(emptyList(), published(), case ?: "a refusal publishes nothing")
    }

    /** The three removals, each of which the local account may do with a confirmed [siblingDevice] besides it. */
    private val removals: List<Pair<String, suspend () -> Outcome<GlobalEventRefusal>>> = listOf(
        "removeOwnDevice" to { service.removeOwnDevice(siblingDevice) },
        "removeThisDevice" to { service.removeThisDevice() },
        "removeOwnAccount" to { service.removeOwnAccount() },
    )

    // --- rules that hold for every removal -----------------------------------------------------------------

    @Test
    fun removals_duringOnboarding_refuseOnboardingActive() = runTest {
        seedLocal()
        seedSibling()

        for (state in listOf(OnboardingState.AWAITING_INTRO, OnboardingState.SYNCING)) {
            onboardingState.value = state
            for ((case, run) in removals) {
                assertRefused(GlobalEventRefusal.OnboardingActive, run(), "$case while $state")
            }
        }
    }

    @Test
    fun removals_provisionalLocalDevice_refuseNotReady() = runTest {
        seedLocal(provisional = true)

        for ((case, run) in removals.drop(1)) assertRefused(GlobalEventRefusal.NotReady, run(), case)
    }

    @Test
    fun removals_frontierUnavailable_refuseNotReady() = runTest {
        seedLocal()
        seedSibling()
        world.globalEvents.onPublish = { throw DagException.FrontierUnavailable(RoomId.GLOBAL) }

        for ((case, run) in removals) assertRefused(GlobalEventRefusal.NotReady, run(), case)
    }

    // --- removeOwnDevice -----------------------------------------------------------------------------------

    @Test
    fun removeOwnDevice_sibling_publishes() = runTest {
        seedLocal()
        seedSibling()

        assertEquals(Outcome.Published, service.removeOwnDevice(siblingDevice))
        assertEquals(listOf(siblingDevice), removedDevices())
    }

    @Test
    fun removeOwnDevice_unknownDevice_refusesTargetNotFound() = runTest {
        seedLocal()

        assertRefused(GlobalEventRefusal.TargetNotFound, service.removeOwnDevice(unknownDevice))
    }

    @Test
    fun removeOwnDevice_strangerDevice_refusesNotOwnDevice() = runTest {
        seedLocal()
        seedAccount(otherAccount, strangerDevice)

        assertRefused(GlobalEventRefusal.NotOwnDevice, service.removeOwnDevice(strangerDevice))
    }

    @Test
    fun removeOwnDevice_localDevice_delegatesToRemoveThisDevice() = runTest {
        seedLocal()
        seedSibling()

        assertEquals(Outcome.Published, service.removeOwnDevice(localDevice))
        assertEquals(listOf(localDevice), removedDevices())
    }

    @Test
    fun removeOwnDevice_provisionalTarget_refusesNotReady() = runTest {
        seedLocal()
        seedSibling(provisional = true)

        assertRefused(GlobalEventRefusal.NotReady, service.removeOwnDevice(siblingDevice))
    }

    @Test
    fun removeOwnDevice_lastConfirmedDeviceWithoutKey_refusesRecoveryKeyRequired() = runTest {
        seedLocal(provisional = true)
        seedSibling()

        assertRefused(GlobalEventRefusal.RecoveryKeyRequired, service.removeOwnDevice(siblingDevice))
    }

    // --- removeThisDevice and removeOwnAccount -------------------------------------------------------------

    @Test
    fun removeThisDevice_publishes() = runTest {
        seedLocal()
        seedSibling()

        assertEquals(Outcome.Published, service.removeThisDevice())
        assertEquals(listOf(localDevice), removedDevices())
    }

    @Test
    fun removeOwnAccount_publishes() = runTest {
        seedLocal()

        assertEquals(Outcome.Published, service.removeOwnAccount())
        assertEquals(listOf<GlobalPublish>(GlobalPublish.RemoveAccount(localAccount, null)), published())
    }

    @Test
    fun removeThisDevice_lastDeviceWithoutKey_refusesRecoveryKeyRequired() = runTest {
        seedLocal()

        assertRefused(GlobalEventRefusal.RecoveryKeyRequired, service.removeThisDevice())
    }

    @Test
    fun removeThisDevice_lastDeviceWithValidKey_publishes() = runTest {
        seedLocal()
        provisioning.recoveryKeyValid = true

        assertEquals(Outcome.Published, service.removeThisDevice(recoveryKey = "YYR1.valid.key"))
        assertEquals(listOf(localDevice), removedDevices())
    }

    @Test
    fun removeThisDevice_lastDeviceWithInvalidKey_refusesRecoveryKeyRequired() = runTest {
        seedLocal()

        assertRefused(GlobalEventRefusal.RecoveryKeyRequired, service.removeThisDevice(recoveryKey = "not-a-key"))
    }

    @Test
    fun removeThisDevice_onlySiblingIsARelay_refusesRecoveryKeyRequired() = runTest {
        seedLocal()
        seedSibling(deviceType = DeviceType.HEADLESS)

        assertRefused(GlobalEventRefusal.RecoveryKeyRequired, service.removeThisDevice())
    }

    @Test
    fun removeOwnAccount_ownerWithoutAFoldValidSuccessor_refusesInvalidSuccessor() = runTest {
        seedLocal(owner = true)
        seedAccount(successorAccount, device = null)

        val successors = mapOf(
            "none" to null,
            "itself" to localAccount,
            "unknown" to AccountId("ghost-account"),
            "without a device" to successorAccount,
        )
        for ((case, successor) in successors) {
            assertRefused(GlobalEventRefusal.InvalidSuccessor, service.removeOwnAccount(successor), case)
        }
    }

    @Test
    fun removeOwnAccount_ownerWithValidSuccessor_publishesHandover() = runTest {
        seedLocal(owner = true)
        seedAccount(successorAccount, successorDevice)

        assertEquals(Outcome.Published, service.removeOwnAccount(successorAccount))
        assertEquals(listOf<GlobalPublish>(GlobalPublish.RemoveAccount(localAccount, successorAccount)), published())
    }

    @Test
    fun removeOwnAccount_nonOwnerWithSuccessor_refusesInvalidSuccessor() = runTest {
        seedLocal()
        seedAccount(successorAccount, successorDevice)

        assertRefused(GlobalEventRefusal.InvalidSuccessor, service.removeOwnAccount(successorAccount))
    }

    // --- updateProfile -------------------------------------------------------------------------------------

    private fun image(name: String, mimeType: String? = "image/png", size: Long? = 10L): ProfileImageChange.Replace {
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

    private suspend fun seedCommittedMedia(vararg entries: Pair<String, MediaRef>) {
        val subject = MetadataSubject.Account(localAccount)
        world.metadata(
            subject,
            RoomId.GLOBAL,
            media = entries.map { (key, ref) -> StoredMediaRef(subject, RoomId.GLOBAL, key, ref) },
        )
    }

    private fun profilePublishes() = world.globalEvents.publishedOf<GlobalPublish.AccountMetadata>()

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
        onboardingState.value = OnboardingState.AWAITING_INTRO

        assertEquals(refusedWith(ProfileUpdateRefusal.NotReady), service.updateProfile(update()))
        assertEquals(emptyList(), published())
    }

    @Test
    fun updateProfile_blankName_refusesInvalidName() = runTest {
        
        assertEquals(
            refusedWith(ProfileUpdateRefusal.InvalidName),
            service.updateProfile(update(displayName = " "))
        )
        assertEquals(emptyList(), published())
    }

    @Test
    fun updateProfile_overlongName_refusesInvalidName() = runTest {
        
        val result = service.updateProfile(update(displayName = "x".repeat(65)))

        assertEquals(refusedWith(ProfileUpdateRefusal.InvalidName), result)
    }

    @Test
    fun updateProfile_badFieldKey_refusesInvalidFieldKey() = runTest {
        
        val result = service.updateProfile(update(fields = mapOf("Bad Key" to "v")))

        assertEquals(refusedWith(ProfileUpdateRefusal.InvalidFieldKey), result)
    }

    @Test
    fun updateProfile_fieldKeyName_refusesInvalidFieldKey() = runTest {
        
        val result = service.updateProfile(update(fields = mapOf("name" to "Other")))

        assertEquals(refusedWith(ProfileUpdateRefusal.InvalidFieldKey), result)
    }

    @Test
    fun updateProfile_fieldsOverBudget_refusesFieldsOverBudget() = runTest {
        orchestratorConfig.value = OrchestratorConfig(metadataBudgetBytes = 20)

        val result = service.updateProfile(update(fields = mapOf("bio" to "x".repeat(40))))

        assertEquals(refusedWith(ProfileUpdateRefusal.FieldsOverBudget), result)
        assertEquals(emptyList(), published())
    }

    @Test
    fun updateProfile_fieldsExactlyAtBudgetWithLongName_publishes() = runTest {
        orchestratorConfig.value = OrchestratorConfig(metadataBudgetBytes = 20)

        val result =
            service.updateProfile(update(displayName = "é".repeat(64), fields = mapOf("bio" to "x".repeat(17))))

        assertEquals(Outcome.Published, result)
    }

    @Test
    fun updateProfile_svgMime_refusesImageUnreadable() = runTest {
        
        val result = service.updateProfile(update(avatar = image("a.svg", mimeType = "image/svg+xml")))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)), result)
        assertTrue(attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_nonImageMime_refusesImageUnreadable() = runTest {
        
        val result =
            service.updateProfile(update(avatar = image("a.pdf", mimeType = "application/pdf")))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)), result)
        assertTrue(attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_unreadableSource_refusesImageUnreadable() = runTest {
        
        val result = service.updateProfile(update(avatar = image("gone.png", size = null)))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)), result)
    }

    @Test
    fun updateProfile_imageOverSmallFileLimit_refusesImageTooLarge() = runTest {
        
        val result = service.updateProfile(update(avatar = image("big.png", size = 1001L)))

        assertEquals(refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.TooLarge)), result)
        assertTrue(attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_importRefusals_mapToProfileRefusals() = runTest {
        val avatar = image("a.png")

        attachments.refusal = SendRefusal.NoSpace
        assertEquals(
            refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.NoSpace)),
            service.updateProfile(update(avatar = avatar))
        )
        attachments.refusal = SendRefusal.FileUnreadable
        assertEquals(
            refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)),
            service.updateProfile(update(avatar = avatar))
        )
        attachments.refusal = SendRefusal.SendFailed
        assertEquals(
            refusedWith(ProfileUpdateRefusal.Image(ImageRefusal.Unreadable)),
            service.updateProfile(update(avatar = avatar))
        )
        assertEquals(emptyList(), published())
    }

    @Test
    fun updateProfile_keep_keepsCommittedMediaAndPublishesNameFirst() = runTest {
        seedCommittedMedia("avatar" to oldAvatar, "bg" to oldBackground, "banner" to coldRef)

        val result = service.updateProfile(update(fields = mapOf("bio" to "hi")))

        assertEquals(Outcome.Published, result)
        val (entries, media) = profilePublishes().single()
        assertEquals(listOf(MetadataEntry("name", "Zoe"), MetadataEntry("bio", "hi")), entries)
        assertEquals(
            setOf(MediaEntry("avatar", oldAvatar), MediaEntry("bg", oldBackground), MediaEntry("banner", coldRef)),
            media.toSet(),
        )
        assertTrue(attachments.prepareCalls.isEmpty())
    }

    @Test
    fun updateProfile_remove_dropsOnlyThatImage() = runTest {
        seedCommittedMedia("avatar" to oldAvatar, "bg" to oldBackground, "banner" to coldRef)

        service.updateProfile(update(avatar = ProfileImageChange.Remove))

        val media = profilePublishes().single().media
        assertEquals(setOf(MediaEntry("bg", oldBackground), MediaEntry("banner", coldRef)), media.toSet())
    }

    @Test
    fun updateProfile_replace_publishesPreparedRefAndConfirms() = runTest {
        seedCommittedMedia("avatar" to oldAvatar, "bg" to oldBackground)

        val result = service.updateProfile(update(avatar = image("new.png")))

        assertEquals(Outcome.Published, result)
        val media = profilePublishes().single().media
        assertEquals(
            setOf(
                MediaEntry("avatar", MediaRef(fileIdOfName("new.png"), "image/png", 100L, MediaSize(8, 6))),
                MediaEntry("bg", oldBackground),
            ),
            media.toSet(),
        )
        assertEquals(listOf(fileIdOfName("new.png")), attachments.confirmed.map { it.fileId })
        assertTrue(attachments.released.isEmpty())
    }

    @Test
    fun updateProfile_frontierUnavailable_releasesAndRefusesNotReady() = runTest {
        world.globalEvents.onPublish = { throw DagException.FrontierUnavailable(RoomId.GLOBAL) }

        val result = service.updateProfile(update(avatar = image("new.png")))

        assertEquals(refusedWith(ProfileUpdateRefusal.NotReady), result)
        assertEquals(listOf(fileIdOfName("new.png")), attachments.released.map { it.fileId })
        assertTrue(attachments.confirmed.isEmpty())
    }

    @Test
    fun updateProfile_noImagesAndNothingCommitted_publishesEmptyMedia() = runTest {
        
        service.updateProfile(update())

        assertEquals(emptyList(), profilePublishes().single().media)
    }
}
