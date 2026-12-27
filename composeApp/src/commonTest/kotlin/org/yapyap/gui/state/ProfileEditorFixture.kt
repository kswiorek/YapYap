@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.files.Path
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.message.PickedFile

/**
 * A [ProfileEditorController] of the local account, whose committed profile has a bio, pronouns and a time zone. The
 * picker answers [pickResult] and the image preparation [prepareResult].
 */
class ProfileEditorFixture(private val scope: TestScope) {
    val identity = FakeIdentityService()
    val account = RecordingAccountService()
    val pickResult: LocalFile = LocalFile("a.png", "image/png", 10, FileSource.LocalPath(Path("/tmp/a.png")))
    val prepared = PickedFile("a.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/p.jpg")), true)
    var prepareResult: PickedFile? = prepared
    val discarded = mutableListOf<PickedFile>()

    fun loaded(): ProfileEditorController {
        identity.profiles[me] =
            AccountProfile(me, "Me", mapOf("bio" to "hi", "pronouns" to "they", "timezone" to "UTC"), null, null)
        val controller = ProfileEditorController(
            scope.backgroundScope, account(me, "Me", online = true, local = true), identity, account,
            pick = { pickResult },
            prepare = { _, _ -> prepareResult },
            discard = { discarded += it },
        )
        controller.load()
        scope.runCurrent()
        return controller
    }
}
