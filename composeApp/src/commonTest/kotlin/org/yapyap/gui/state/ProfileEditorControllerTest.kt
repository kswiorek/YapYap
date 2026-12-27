@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.message.PickedFile

class ProfileEditorControllerTest {

    private fun TestScope.fixture() = ProfileEditorFixture(this)

    @Test
    fun load_fillsTheDraftFromTheCommittedProfile() = runTest {
        val f = fixture()
        val controller = f.loaded()

        val draft = controller.state.value.draft
        assertEquals("hi", draft.bio)
        assertEquals("they", draft.pronouns)
        assertFalse(controller.state.value.canSave)
    }

    @Test
    fun save_buildsOneUpdateKeepingOtherFieldsAndDroppingBlankOnes() = runTest {
        val f = fixture()
        val controller = f.loaded()
        controller.setDisplayName(" New ")
        controller.setPronouns("  ")
        controller.setLinks("https://example.org")
        var saved = false

        controller.save { saved = true }
        runCurrent()

        val update = f.account.updates.single()
        assertEquals("New", update.displayName)
        assertEquals(mapOf("bio" to "hi", "timezone" to "UTC", "links" to "https://example.org"), update.fields)
        assertEquals(ProfileImageChange.Keep, update.avatar)
        assertTrue(saved)
    }

    @Test
    fun save_twiceWhileInFlight_publishesOnce() = runTest {
        val f = fixture()
        val controller = f.loaded()
        controller.setBio("changed")

        controller.save {}
        controller.save {}
        runCurrent()

        assertEquals(1, f.account.updates.size)
    }

    @Test
    fun typing_doesNotPublish() = runTest {
        val f = fixture()
        val controller = f.loaded()

        controller.setBio("a")
        controller.setBio("ab")
        runCurrent()

        assertTrue(f.account.updates.isEmpty())
    }

    @Test
    fun chooseAvatar_replacesWithThePreparedFile() = runTest {
        val f = fixture()
        val controller = f.loaded()

        controller.chooseAvatar()
        runCurrent()
        controller.save {}
        runCurrent()

        assertEquals(ProfileImageChange.Replace(f.prepared), f.account.updates.single().avatar)
        assertEquals(ProfileImageChange.Keep, f.account.updates.single().background)
    }

    @Test
    fun chooseAvatar_twice_discardsTheFirstPreparedFile() = runTest {
        val f = fixture()
        val controller = f.loaded()
        val second = PickedFile("b.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/q.jpg")), true)

        controller.chooseAvatar()
        runCurrent()
        f.prepareResult = second
        controller.chooseAvatar()
        runCurrent()

        assertEquals(listOf(f.prepared), f.discarded)
    }

    @Test
    fun setAvatar_removeAfterChoosing_discardsThePreparedFile() = runTest {
        val f = fixture()
        val controller = f.loaded()
        controller.chooseAvatar()
        runCurrent()

        controller.setAvatar(ProfileImageChange.Remove)

        assertEquals(listOf(f.prepared), f.discarded)
    }

    @Test
    fun dispose_unsavedDraft_discardsThePreparedFile() = runTest {
        val f = fixture()
        val controller = f.loaded()
        controller.chooseAvatar()
        runCurrent()

        controller.dispose()

        assertEquals(listOf(f.prepared), f.discarded)
    }

    @Test
    fun dispose_afterSave_keepsThePreparedFile() = runTest {
        val f = fixture()
        val controller = f.loaded()
        controller.chooseAvatar()
        runCurrent()
        controller.save {}
        runCurrent()

        controller.dispose()

        assertTrue(f.discarded.isEmpty())
    }

    @Test
    fun removeBackground_sendsRemove() = runTest {
        val f = fixture()
        val controller = f.loaded()

        controller.setBackground(ProfileImageChange.Remove)
        controller.save {}
        runCurrent()

        assertEquals(ProfileImageChange.Remove, f.account.updates.single().background)
    }

    @Test
    fun save_withBlankName_isNotAllowed() = runTest {
        val f = fixture()
        val controller = f.loaded()

        controller.setDisplayName("  ")

        assertFalse(controller.state.value.canSave)
        assertNull(controller.state.value.error)
    }
}
