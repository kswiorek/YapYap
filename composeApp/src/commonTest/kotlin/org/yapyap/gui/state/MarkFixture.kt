@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

/** A [MarkController] of one room over a [FakeMessagingService]. */
class MarkFixture(private val scope: TestScope) {
    val target = MessageId(Uuid.random())
    val errors = ShownTexts()
    val messaging = FakeMessagingService()
    val controller = MarkController(scope.backgroundScope, messaging, RoomId(Uuid.random()), errors)

    /** Lets the time in which a change can still be taken back run out. */
    fun passWindow() {
        scope.advanceTimeBy(3_100)
        scope.runCurrent()
    }
}
