package org.yapyap.gui.platform.input

import com.sun.jna.Library
import com.sun.jna.Native
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

@Suppress("FunctionName")
interface InputLibC : Library {
    fun open(path: String, flags: Int): Int
    fun read(file: Int, buffer: ByteArray, count: Long): Long
    fun close(file: Int): Int
}

/** The kernel's joystick devices (`/dev/input/js*`), which the user at the computer may read. */
internal class LinuxControllers(private val directory: Path = Path.of("/dev/input")) : ControllerReader {
    private val c by lazy { Native.load("c", InputLibC::class.java) }

    override fun invoke(): Map<String, ControllerState> {
        if (!Files.isDirectory(directory)) return emptyMap()
        return directory.listDirectoryEntries("js*").mapNotNull { device -> read(device)?.let { device.name to it } }.toMap()
    }

    /** Null for a device that is gone or that this user may not read. */
    private fun read(device: Path): ControllerState? {
        val file = c.open(device.toString(), O_RDONLY or O_NONBLOCK or O_CLOEXEC)
        if (file < 0) return null
        try {
            // Whoever opens the device is told first what everything is at.
            val events = ByteArray(EVENT_BYTES * MAX_EVENTS)
            val read = c.read(file, events, events.size.toLong()).toInt()
            return if (read > 0) joystickState(ByteBuffer.wrap(events, 0, read)) else null
        } finally {
            c.close(file)
        }
    }

    private companion object {
        const val O_RDONLY = 0
        const val O_NONBLOCK = 0x800
        const val O_CLOEXEC = 0x80000

        /** More than the kernel keeps for one reader. */
        const val MAX_EVENTS = 256
    }
}

/** `struct js_event`: a time (4 bytes), a value (2), a type (1) and the number of the button or axis (1). */
private const val EVENT_BYTES = 8
private const val VALUE_OFFSET = 4
private const val TYPE_OFFSET = 6
private const val NUMBER_OFFSET = 7
private const val JS_EVENT_BUTTON = 1
private const val JS_EVENT_AXIS = 2

/** What the `js_event`s in [events] leave everything at. */
internal fun joystickState(events: ByteBuffer): ControllerState {
    events.order(ByteOrder.nativeOrder())
    val pressed = mutableSetOf<Int>()
    val axes = sortedMapOf<Int, Int>()
    for (at in events.position()..events.limit() - EVENT_BYTES step EVENT_BYTES) {
        val value = events.getShort(at + VALUE_OFFSET).toInt()
        val number = events.get(at + NUMBER_OFFSET).toUByte().toInt()
        // The bit that marks the first events, those of the state so far, is left aside.
        when (events.get(at + TYPE_OFFSET).toInt() and 0x7f) {
            JS_EVENT_BUTTON -> if (value != 0) pressed += number else pressed -= number
            JS_EVENT_AXIS -> axes[number] = value
        }
    }
    return ControllerState(pressed, axes.values.toList())
}
