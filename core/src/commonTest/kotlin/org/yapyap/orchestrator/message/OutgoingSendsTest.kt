package org.yapyap.orchestrator.message

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.OutgoingFile
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.OutgoingSends
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * The registry behind `MessagingService.outgoingSends`: report lifetime and the gate that drops a
 * send arriving after `clear()` (the messaging service calls it from `stop()`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutgoingSendsTest {
    private fun report() = OutgoingSend(
        sendId = Uuid.random(),
        roomId = RoomId(Uuid.random()),
        content = "text",
        files = listOf(OutgoingFile("a.bin", 0L, 0L, null)),
        state = OutgoingSendState.Preparing,
    )

    @Test
    fun launch_afterClear_dropsTheSend() = runTest {
        val sends = OutgoingSends()
        val dropped = report()
        sends.clear()
        var ran = false

        sends.launch(this, dropped) { ran = true }
        advanceUntilIdle()

        assertTrue(sends.sends.value.isEmpty(), "a send accepted after stop registers no report")
        assertFalse(ran, "a send accepted after stop never starts its job")
        // And nothing can resurrect it through the update path.
        sends.update(dropped.sendId) { it.copy(state = OutgoingSendState.Failed(null)) }
        assertTrue(sends.sends.value.isEmpty())
    }

    @Test
    fun clear_cancelsStillPreparingSends_andEmptiesEveryReport() = runTest {
        val sends = OutgoingSends()
        val gate = CompletableDeferred<Unit>()
        var started = false
        var cancelled = false
        val preparing = report()

        sends.launch(this, preparing) {
            started = true
            try {
                gate.await()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        advanceUntilIdle()
        assertTrue(started, "the accepted send starts")
        assertEquals(1, sends.sends.value.size, "the accepted send owns its report")
        assertEquals(OutgoingSendState.Preparing, sends.sends.value.getValue(preparing.sendId).state)

        sends.clear()
        advanceUntilIdle()

        assertTrue(sends.sends.value.isEmpty(), "clear empties every report")
        assertTrue(cancelled, "clear cancels a send still preparing")
    }
}
