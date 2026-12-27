@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

/** A started [ThreadsController] of one room over [messaging], which a test may set up before it asks for [started]. */
class ThreadsFixture(private val scope: TestScope) {
    val room = RoomId(Uuid.random())
    val root = MessageId(Uuid.random())
    val errors = ShownTexts()
    val messaging = FakeMessagingService()

    fun summary(rootId: MessageId = root, replies: Int = 1) =
        ThreadSummary(rootId, "name", replies, Instant.fromEpochMilliseconds(0))

    fun started() = ThreadsController(scope.backgroundScope, messaging, room, errors).also {
        it.start()
        scope.runCurrent()
    }
}
