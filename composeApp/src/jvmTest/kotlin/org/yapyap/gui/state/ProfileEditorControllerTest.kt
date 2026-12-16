package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.platform.LocalFile
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.account.ProfileUpdateRefusal
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.IdentityStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.refusal_profile_image_too_large
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileEditorControllerTest {
    private val me = AccountId("me")
    private val local = AccountView(
        me, "Me", AccountRole.MEMBER, IdentityStatus.ACTIVE, true,
        AccountAvailability(AvailabilityLabel.ONLINE, null), emptyList(),
    )
    private val identity = FakeProfileIdentityService()
    private val account = RecordingAccountService()
    private val pickedFile = LocalFile("a.png", "image/png", 10, FileSource.LocalPath(Path("/tmp/a.png")))
    private val prepared = PickedFile("a.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/p.jpg")), true)
    private var pickResult: LocalFile? = pickedFile
    private var prepareResult: PickedFile? = prepared
    private val discarded = mutableListOf<PickedFile>()

    private fun TestScope.controller() = ProfileEditorController(
        backgroundScope, local, identity, account,
        pick = { pickResult },
        prepare = { _, _ -> prepareResult },
        discard = { discarded += it },
    )

    private fun TestScope.loaded(): ProfileEditorController {
        identity.profiles[me] = AccountProfile(
            me, "Me", mapOf("bio" to "hi", "pronouns" to "they", "timezone" to "UTC"), null, null,
        )
        return controller().also {
            it.load()
            runCurrent()
        }
    }

    @Test
    fun load_fillsTheDraftFromTheCommittedProfile() = runTest {
        val controller = loaded()

        val draft = controller.state.value.draft
        assertEquals("hi", draft.bio)
        assertEquals("they", draft.pronouns)
        assertFalse(controller.state.value.canSave)
    }

    @Test
    fun save_buildsOneUpdateKeepingOtherFieldsAndDroppingBlankOnes() = runTest {
        val controller = loaded()
        controller.setDisplayName(" New ")
        controller.setPronouns("  ")
        controller.setLinks("https://example.org")
        var saved = false

        controller.save { saved = true }
        runCurrent()

        val update = account.updates.single()
        assertEquals("New", update.displayName)
        assertEquals(mapOf("bio" to "hi", "timezone" to "UTC", "links" to "https://example.org"), update.fields)
        assertEquals(ProfileImageChange.Keep, update.avatar)
        assertTrue(saved)
    }

    @Test
    fun save_twiceWhileInFlight_publishesOnce() = runTest {
        val controller = loaded()
        controller.setBio("changed")

        controller.save {}
        controller.save {}
        runCurrent()

        assertEquals(1, account.updates.size)
    }

    @Test
    fun typing_doesNotPublish() = runTest {
        val controller = loaded()

        controller.setBio("a")
        controller.setBio("ab")
        runCurrent()

        assertTrue(account.updates.isEmpty())
    }

    @Test
    fun chooseAvatar_replacesWithThePreparedFile() = runTest {
        val controller = loaded()

        controller.chooseAvatar()
        runCurrent()
        controller.save {}
        runCurrent()

        assertEquals(ProfileImageChange.Replace(prepared), account.updates.single().avatar)
        assertEquals(ProfileImageChange.Keep, account.updates.single().background)
    }

    @Test
    fun chooseAvatar_twice_discardsTheFirstPreparedFile() = runTest {
        val controller = loaded()
        val second = PickedFile("b.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/q.jpg")), true)

        controller.chooseAvatar()
        runCurrent()
        prepareResult = second
        controller.chooseAvatar()
        runCurrent()

        assertEquals(listOf(prepared), discarded)
    }

    @Test
    fun setAvatar_removeAfterChoosing_discardsThePreparedFile() = runTest {
        val controller = loaded()
        controller.chooseAvatar()
        runCurrent()

        controller.setAvatar(ProfileImageChange.Remove)

        assertEquals(listOf(prepared), discarded)
    }

    @Test
    fun dispose_unsavedDraft_discardsThePreparedFile() = runTest {
        val controller = loaded()
        controller.chooseAvatar()
        runCurrent()

        controller.dispose()

        assertEquals(listOf(prepared), discarded)
    }

    @Test
    fun dispose_afterSave_keepsThePreparedFile() = runTest {
        val controller = loaded()
        controller.chooseAvatar()
        runCurrent()
        controller.save {}
        runCurrent()

        controller.dispose()

        assertTrue(discarded.isEmpty())
    }

    @Test
    fun removeBackground_sendsRemove() = runTest {
        val controller = loaded()

        controller.setBackground(ProfileImageChange.Remove)
        controller.save {}
        runCurrent()

        assertEquals(ProfileImageChange.Remove, account.updates.single().background)
    }

    @Test
    fun chooseAvatar_unreadableImage_setsAnErrorAndKeepsTheDraft() = runTest {
        val controller = loaded()
        prepareResult = null

        controller.chooseAvatar()
        runCurrent()

        assertNotNull(controller.state.value.error)
        assertEquals(ProfileImageChange.Keep, controller.state.value.draft.avatar)
    }

    @Test
    fun save_refused_showsTheRefusalAndDoesNotReportSaved() = runTest {
        val controller = loaded()
        controller.setBio("changed")
        account.result = Outcome.Refused(ProfileUpdateRefusal.Image(ImageRefusal.TooLarge))
        var saved = false

        controller.save { saved = true }
        runCurrent()

        assertEquals(getString(Res.string.refusal_profile_image_too_large), controller.state.value.error)
        assertFalse(saved)
        assertTrue(controller.state.value.canSave)
    }

    @Test
    fun save_withBlankName_isNotAllowed() = runTest {
        val controller = loaded()

        controller.setDisplayName("  ")

        assertFalse(controller.state.value.canSave)
        assertNull(controller.state.value.error)
    }
}
