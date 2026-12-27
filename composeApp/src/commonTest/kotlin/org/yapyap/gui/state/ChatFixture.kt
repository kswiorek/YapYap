@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.files.Path
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.OutgoingFile
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

/** A [ChatController] of one room over [messaging], for the local account [localId]. */
class ChatFixture(private val scope: TestScope) {
    val room = RoomId(Uuid.random())
    val sendId = Uuid.random()
    val file = LocalFile("a.txt", "text/plain", 100, FileSource.LocalPath(Path("/tmp/a.txt")))
    val errors = ShownTexts()
    var localId: AccountId? = me
    val messaging = FakeMessagingService()

    fun controller() = ChatController(scope.backgroundScope, messaging, room, { localId }, { null }, errors)

    fun started() = controller().also {
        it.start()
        scope.runCurrent()
    }

    /** The core's report of the send [sendId], with one file. */
    fun report(state: OutgoingSendState, refusal: SendRefusal? = null) =
        OutgoingSend(sendId, room, "hello", listOf(OutgoingFile("a.txt", 10, 100, refusal)), state)

    /** The message of a send, as it lands in the window. */
    fun landed(id: MessageId) = RoomFixtures.text("hello", from = me, id = id)
}
