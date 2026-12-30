package org.yapyap.gui.platform.input

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerInputTest {
    private val rest = ControllerState(emptySet(), listOf(0, -32767))

    /** What [controllersIdle] says at each look, 5 s apart, for being away after 10 s, with one controller at [states]. */
    private suspend fun TestScope.idleAt(vararg states: ControllerState?): List<Boolean> {
        val looks = states.iterator()
        return controllersIdle(10.seconds, InputConfig(), testTimeSource) {
            looks.next()?.let { mapOf("js0" to it) }.orEmpty()
        }.take(states.size - 1).toList()
    }

    @Test
    fun controllersIdle_buttonPressed_isUse_untilNoneWasForTheTime() = runTest {
        val pressed = rest.copy(pressed = setOf(3))
        assertEquals(listOf(false, false, false, true), idleAt(rest, pressed, rest, rest, rest))
    }

    @Test
    fun controllersIdle_switchStaysOn_isNoUse() = runTest {
        val on = rest.copy(pressed = setOf(3))
        assertEquals(listOf(true, true), idleAt(on, on, on))
    }

    @Test
    fun controllersIdle_stickMoved_isUse() = runTest {
        assertEquals(listOf(true, false), idleAt(rest, rest, rest.copy(axes = listOf(20000, -32767))))
    }

    @Test
    fun controllersIdle_stickDriftsOrControllerIsConnected_isNoUse() = runTest {
        assertEquals(listOf(true, true, true), idleAt(null, rest, rest.copy(axes = listOf(900, -32767)), null))
    }

    @Test
    fun controllersIdle_cannotBeRead_leavesItToTheOtherInput() = runTest {
        assertEquals(listOf(true), controllersIdle(10.seconds, InputConfig(), testTimeSource) { error("no library") }.toList())
    }

    @Test
    fun joystickState_takesTheLastValueOfEachButtonAndAxis() {
        val events = ByteBuffer.allocate(6 * 8).order(ByteOrder.nativeOrder())
        fun event(type: Int, number: Int, value: Int) {
            events.putInt(0).putShort(value.toShort()).put(type.toByte()).put(number.toByte())
        }
        event(0x81, 0, 1)
        event(0x81, 1, 1)
        event(0x82, 1, -32767)
        event(0x82, 0, 5)
        event(1, 0, 0)
        event(2, 0, -20000)
        events.flip()
        assertEquals(ControllerState(setOf(1), listOf(-20000, -32767)), joystickState(events))
    }

    @Test
    fun xInputState_readsButtonsSticksAndTriggersUnsigned() {
        val state = XInputState().apply { buttons = 0x8001.toShort(); rightTrigger = -1; leftX = -32768 }.toControllerState()
        assertEquals(ControllerState(setOf(0, 15), listOf(0, 65535, -32768, 0, 0, 0)), state)
    }

    @Test
    fun joyInfo_hatPushed_countsAsAButton_centredDoesNot() {
        assertEquals(setOf(32), JoyInfo().apply { pov = 9000 }.toControllerState().pressed)
        assertEquals(emptySet(), JoyInfo().apply { pov = 0xffff }.toControllerState().pressed)
    }
}
