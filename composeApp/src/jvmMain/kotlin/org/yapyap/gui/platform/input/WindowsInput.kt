package org.yapyap.gui.platform.input

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** `LASTINPUTINFO`: the tick count of the session's last input. */
@Structure.FieldOrder("cbSize", "dwTime")
class LastInputInfo : Structure() {
    @JvmField
    var cbSize: Int = 0

    @JvmField
    var dwTime: Int = 0
}

@Suppress("FunctionName")
interface InputUser32 : StdCallLibrary {
    fun GetLastInputInfo(info: LastInputInfo): Boolean
}

@Suppress("FunctionName")
interface InputKernel32 : StdCallLibrary {
    fun GetTickCount(): Int
}

@Suppress("FunctionName")
interface InputWtsApi32 : StdCallLibrary {
    fun WTSQuerySessionInformationW(
        server: Pointer?,
        sessionId: Int,
        infoClass: Int,
        buffer: PointerByReference,
        bytesReturned: IntByReference,
    ): Boolean

    fun WTSFreeMemory(memory: Pointer)
}

/** The time since the last key or pointer input in this Windows session. */
internal class WindowsIdle(private val config: InputConfig) : IdleSource {
    private val user32 by lazy { Native.load("user32", InputUser32::class.java) }
    private val kernel32 by lazy { Native.load("kernel32", InputKernel32::class.java) }

    override suspend fun available(): Boolean = true

    override fun idle(after: Duration): Flow<Boolean> = polledIdle(after, config) {
        val info = LastInputInfo().apply { cbSize = size() }
        check(user32.GetLastInputInfo(info)) { "GetLastInputInfo failed" }
        ticksBetween(info.dwTime, kernel32.GetTickCount())
    }
}

/** The time from tick count [from] to [to], both unsigned milliseconds that wrap around every 49.7 days. */
internal fun ticksBetween(from: Int, to: Int): Duration = (to - from).toUInt().toLong().milliseconds

private const val WTS_CURRENT_SESSION = -1
private const val WTS_SESSION_INFO_EX = 25

/** `WTSINFOEXW`: a level, then, 8-byte aligned, the session's id, its state and its flags. */
private const val LEVEL_OFFSET = 0L
private const val SESSION_FLAGS_OFFSET = 16L
private const val WTS_SESSIONSTATE_LOCK = 0

/** Whether this Windows session is locked, asked every [InputConfig.pollInterval]. */
internal fun windowsLocked(config: InputConfig): Flow<Boolean> = flow {
    val wts = Native.load("wtsapi32", InputWtsApi32::class.java)
    while (true) {
        emit(isSessionLocked(wts))
        delay(config.pollInterval)
    }
}

private fun isSessionLocked(wts: InputWtsApi32): Boolean {
    val buffer = PointerByReference()
    if (!wts.WTSQuerySessionInformationW(null, WTS_CURRENT_SESSION, WTS_SESSION_INFO_EX, buffer, IntByReference())) return false
    val info = buffer.value
    try {
        return info.getInt(LEVEL_OFFSET) == 1 && info.getInt(SESSION_FLAGS_OFFSET) == WTS_SESSIONSTATE_LOCK
    } finally {
        wts.WTSFreeMemory(info)
    }
}
