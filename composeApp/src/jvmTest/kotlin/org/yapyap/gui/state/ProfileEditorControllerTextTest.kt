@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getString
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.account.ProfileUpdateRefusal
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.refusal_profile_image_too_large

class ProfileEditorControllerTextTest {

    private fun TestScope.fixture() = ProfileEditorFixture(this)

    @Test
    fun chooseAvatar_unreadableImage_setsAnErrorAndKeepsTheDraft() = runTest {
        val f = fixture()
        val controller = f.loaded()
        f.prepareResult = null

        controller.chooseAvatar()
        runCurrent()

        assertNotNull(awaitSignal { controller.state.first { it.error != null } }.error)
        assertEquals(ProfileImageChange.Keep, controller.state.value.draft.avatar)
    }

    @Test
    fun save_refused_showsTheRefusalAndDoesNotReportSaved() = runTest {
        val f = fixture()
        val controller = f.loaded()
        controller.setBio("changed")
        f.account.result = Outcome.Refused(ProfileUpdateRefusal.Image(ImageRefusal.TooLarge))
        var saved = false

        controller.save { saved = true }
        runCurrent()

        val error = awaitSignal { controller.state.first { it.error != null } }.error
        assertEquals(getString(Res.string.refusal_profile_image_too_large), error)
        assertFalse(saved)
        assertTrue(controller.state.value.canSave)
    }
}
