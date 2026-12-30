package org.yapyap.gui.platform.input

import com.sun.jna.Native
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary

/** `XINPUT_STATE`, its `XINPUT_GAMEPAD` written out. */
@Structure.FieldOrder(
    "packetNumber", "buttons", "leftTrigger", "rightTrigger", "leftX", "leftY", "rightX", "rightY",
)
class XInputState : Structure() {
    @JvmField
    var packetNumber: Int = 0

    @JvmField
    var buttons: Short = 0

    @JvmField
    var leftTrigger: Byte = 0

    @JvmField
    var rightTrigger: Byte = 0

    @JvmField
    var leftX: Short = 0

    @JvmField
    var leftY: Short = 0

    @JvmField
    var rightX: Short = 0

    @JvmField
    var rightY: Short = 0
}

/** `JOYINFOEX`. */
@Structure.FieldOrder(
    "size", "flags", "x", "y", "z", "r", "u", "v", "buttons", "buttonNumber", "pov", "reserved1", "reserved2",
)
class JoyInfo : Structure() {
    @JvmField
    var size: Int = 0

    @JvmField
    var flags: Int = 0

    @JvmField
    var x: Int = 0

    @JvmField
    var y: Int = 0

    @JvmField
    var z: Int = 0

    @JvmField
    var r: Int = 0

    @JvmField
    var u: Int = 0

    @JvmField
    var v: Int = 0

    @JvmField
    var buttons: Int = 0

    @JvmField
    var buttonNumber: Int = 0

    @JvmField
    var pov: Int = 0

    @JvmField
    var reserved1: Int = 0

    @JvmField
    var reserved2: Int = 0
}

@Suppress("FunctionName")
interface InputXInput : StdCallLibrary {
    fun XInputGetState(user: Int, state: XInputState): Int
}

@Suppress("FunctionName")
interface InputWinMm : StdCallLibrary {
    fun joyGetPosEx(joystick: Int, info: JoyInfo): Int
}

/**
 * XInput for Xbox controllers, which the other interface tells only to the window in front, and Windows' joystick
 * interface for the rest, such as PlayStation ones.
 */
internal class WindowsControllers : ControllerReader {
    private val xInput by lazy { Native.load("xinput1_4", InputXInput::class.java) }
    private val winMm by lazy { Native.load("winmm", InputWinMm::class.java) }

    override fun invoke(): Map<String, ControllerState> = buildMap {
        for (user in 0 until XINPUT_USERS) {
            val state = XInputState()
            if (xInput.XInputGetState(user, state) == SUCCESS) put("xinput$user", state.toControllerState())
        }
        for (joystick in 0 until JOYSTICKS) {
            val info = JoyInfo().apply { size = size(); flags = JOY_RETURNALL }
            if (winMm.joyGetPosEx(joystick, info) == SUCCESS) put("joystick$joystick", info.toControllerState())
        }
    }

    private companion object {
        const val SUCCESS = 0
        const val XINPUT_USERS = 4
        const val JOYSTICKS = 16
        const val JOY_RETURNALL = 0xff
    }
}

private const val POV_CENTERED = 0xffff

/** The number the point-of-view hat counts as, after the 32 buttons. */
private const val POV_BUTTON = 32

internal fun XInputState.toControllerState() = ControllerState(
    pressed = setBits(buttons.toInt() and 0xffff),
    // The triggers' 256 steps over the range the sticks have.
    axes = listOf(leftTrigger, rightTrigger).map { it.toUByte().toInt() * 257 } +
            listOf(leftX, leftY, rightX, rightY).map(Short::toInt),
)

internal fun JoyInfo.toControllerState() = ControllerState(
    pressed = setBits(buttons) + if (pov and 0xffff == POV_CENTERED) emptySet() else setOf(POV_BUTTON),
    axes = listOf(x, y, z, r, u, v),
)

private fun setBits(bits: Int): Set<Int> = (0 until Int.SIZE_BITS).filterTo(mutableSetOf()) { bits ushr it and 1 == 1 }
