package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class CatchUpHintTest {
    @Test
    fun catchingUp_eachRoom_countsForItsOwnWindow() = runTest {
        val first = RoomId(Uuid.random())
        val second = RoomId(Uuid.random())
        val missing = MutableStateFlow(setOf(first))
        var shown = emptySet<RoomId>()
        backgroundScope.launch {
            catchingUp(missing, 2.minutes) { testScheduler.currentTime.milliseconds }.collect { shown = it }
        }
        runCurrent()
        assertEquals(setOf(first), shown)

        advanceTimeBy(1.minutes)
        missing.value = setOf(first, second)
        runCurrent()
        assertEquals(setOf(first, second), shown)

        advanceTimeBy(1.minutes + 1.seconds)
        assertEquals(setOf(second), shown)

        missing.value = emptySet()
        runCurrent()
        assertEquals(emptySet(), shown)
        missing.value = setOf(first)
        runCurrent()
        assertEquals(setOf(first), shown, "missing messages anew")
    }
}
