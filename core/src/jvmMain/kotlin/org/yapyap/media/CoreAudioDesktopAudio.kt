package org.yapyap.media

import com.sun.jna.Callback
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Desktop sound on macOS through a Core Audio process tap (macOS 14.4 and later, [available]): the sound of every
 * process but ours, or of one app's processes, read through a private aggregate device that holds only the tap, so the
 * user's output device is never touched. macOS asks the user once whether YapYap may record the system's audio; until
 * they agree, and when they refuse, the tap delivers silence and no error.
 *
 * An app's sound often comes from a helper that macOS starts on its behalf (a browser's audio process), so an app is
 * the process macOS holds responsible for the one that plays.
 */
internal class CoreAudioDesktopAudio(private val config: MediaConfig) : DesktopAudioCapture {
    override fun apps(own: ProcessHandle): List<AudioApp> =
        audioProcesses()
            .filter { it.playing && !isYapYap(it.pid, own) }
            .map { responsiblePid(it.pid) }
            .distinct()
            .filterNot { isYapYap(it, own) }
            .map { pid -> AudioApp(AudioAppId(pid.toString()), appName(pid)) }
            .sortedBy { it.name.lowercase() }

    /** [ended] is never called: a tap goes on, silent, whatever its apps and the output device do. */
    override fun start(
        target: DesktopAudio,
        own: ProcessHandle,
        ended: () -> Unit,
        blocks: (ByteArray) -> Unit,
    ): AutoCloseable {
        val app = (target as? DesktopAudio.App)?.app?.value?.let { it.toLongOrNull() ?: error("Not a process id: $it") }
        val tapped = {
            val processes = audioProcesses()
            when (target) {
                DesktopAudio.AllButOurs ->
                    TappedProcesses(excluded = true, processes.filter { isYapYap(it.pid, own) }.map { it.id })

                is DesktopAudio.App ->
                    TappedProcesses(excluded = false, processes.filter { it.pid == app || responsiblePid(it.pid) == app }.map { it.id })
            }
        }
        return TapCapture(tapped, own.pid(), blocks, config)
    }

    companion object {
        /** Whether this macOS has process taps. */
        fun available(osVersion: String = System.getProperty("os.version").orEmpty()): Boolean {
            val parts = osVersion.split('.').map { it.toIntOrNull() ?: 0 }
            val major = parts.getOrElse(0) { 0 }
            return major > 14 || (major == 14 && parts.getOrElse(1) { 0 } >= 4)
        }
    }
}

/** The processes a tap takes, by their Core Audio object: only [processes], or every one but them when [excluded]. */
private data class TappedProcesses(val excluded: Boolean, val processes: List<Int>)

/** A process as Core Audio knows it: its object there, and whether it plays sound now. */
private data class AudioProcess(val id: Int, val pid: Long, val playing: Boolean)

/**
 * One running tap feeding a [BlockMixer]. A watcher thread keeps the tap on the processes [tapped] names, since an app
 * may start its audio process anew, and follows the tap's sample rate, which changes with the output device.
 */
private class TapCapture(
    private val tapped: () -> TappedProcesses,
    ownPid: Long,
    blocks: (ByteArray) -> Unit,
    private val config: MediaConfig,
) : AutoCloseable {
    private val undo = ArrayDeque<() -> Unit>()
    private val stopping = CountDownLatch(1)

    @Volatile
    private var sampleRate = SAMPLE_RATE.toDouble()

    init {
        try {
            open(ownPid, blocks)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun open(ownPid: Long, blocks: (ByteArray) -> Unit) {
        var current = tapped()
        // Without our own process left out, the others would hear themselves; it is there from our first Core Audio call.
        check(!current.excluded || processObject(ownPid) in current.processes) { "Core Audio does not know our process" }

        val description = tapDescription(current)
        undo.addFirst { objc("objc_release").invokeVoid(arrayOf(description)) }
        val tapRef = IntByReference()
        coreAudio.getFunction("AudioHardwareCreateProcessTap").invokeInt(arrayOf(description, tapRef))
            .checkStatus("AudioHardwareCreateProcessTap")
        val tap = tapRef.value
        undo.addFirst { coreAudio.getFunction("AudioHardwareDestroyProcessTap").invokeInt(arrayOf(tap)) }
        sampleRate = tapSampleRate(tap)

        val device = aggregateDevice(tap)
        undo.addFirst { coreAudio.getFunction("AudioHardwareDestroyAggregateDevice").invokeInt(arrayOf(device)) }

        val mixer = BlockMixer(blocks, config)
        undo.addFirst(mixer::close)
        val input = mixer.input()
        val reader = TapReader({ sampleRate }) { pcm, size -> input.write(pcm, size) }
        Native.setCallbackThreadInitializer(reader, CallbackThreadInitializer(true, false, "core-audio-tap"))
        val procRef = PointerByReference()
        coreAudio.getFunction("AudioDeviceCreateIOProcID").invokeInt(arrayOf(device, reader, null, procRef))
            .checkStatus("AudioDeviceCreateIOProcID")
        // The callback object is held by this closure for as long as Core Audio may call it.
        undo.addFirst {
            coreAudio.getFunction("AudioDeviceDestroyIOProcID").invokeInt(arrayOf(device, procRef.value))
            Native.setCallbackThreadInitializer(reader, null)
        }
        coreAudio.getFunction("AudioDeviceStart").invokeInt(arrayOf(device, procRef.value)).checkStatus("AudioDeviceStart")
        undo.addFirst { coreAudio.getFunction("AudioDeviceStop").invokeInt(arrayOf(device, procRef.value)) }

        val watcher = Thread({
            while (!stopping.await(config.tapRefresh.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                current = refresh(tap, description, current)
            }
        }, "core-audio-tap-watcher").apply {
            isDaemon = true
            start()
        }
        undo.addFirst {
            stopping.countDown()
            watcher.join()
        }
    }

    /** Brings the tap to the processes there are now; the ones it takes afterwards. A failure leaves it as it was. */
    private fun refresh(tap: Int, description: Pointer, current: TappedProcesses): TappedProcesses = try {
        sampleRate = tapSampleRate(tap)
        val wanted = tapped()
        if (wanted != current) {
            inAutoreleasePool {
                withProcessArray(wanted.processes) { send(description, "setProcesses:", it) }
            }
            setObject(tap, TAP_DESCRIPTION, description)
        }
        wanted
    } catch (e: IllegalStateException) {
        AppLog.warn(
            component = LogComponent.MEDIA,
            event = LogEvent.MEDIA_SOURCE_FAILED,
            message = "The desktop sound capture could not follow the running apps",
            fields = mapOf("error" to e.toString()),
        )
        current
    }

    override fun close() {
        while (undo.isNotEmpty()) undo.removeFirst()()
    }
}

/** Core Audio's `AudioDeviceIOProc`. */
internal fun interface IoProc : Callback {
    @Suppress("LongParameterList")
    fun invoke(
        device: Int, now: Pointer?, input: Pointer?, inputTime: Pointer?, output: Pointer?, outputTime: Pointer?,
        client: Pointer?,
    ): Int
}

/** Turns the tap's 32-bit float sound into 16-bit stereo at [SAMPLE_RATE], on Core Audio's thread. */
private class TapReader(private val sampleRate: () -> Double, private val pcm: (ByteArray, Int) -> Unit) : IoProc {
    private val converter = FloatStereoConverter()
    private var samples = FloatArray(0)

    override fun invoke(
        device: Int, now: Pointer?, input: Pointer?, inputTime: Pointer?, output: Pointer?, outputTime: Pointer?,
        client: Pointer?,
    ): Int {
        if (input == null || input.getInt(0) == 0) return 0
        val channels = input.getInt(BUFFER_LIST_FIRST)
        val count = input.getInt(BUFFER_LIST_FIRST + 4) / Float.SIZE_BYTES
        val data = input.getPointer(BUFFER_LIST_FIRST + 8) ?: return 0
        if (channels == 0 || count == 0) return 0
        if (samples.size < count) samples = FloatArray(count)
        data.read(0, samples, 0, count)
        val size = converter.convert(samples, count, channels, sampleRate())
        pcm(converter.pcm, size)
        return 0
    }

    private companion object {
        /** `AudioBufferList.mBuffers`, after the count and its padding. */
        const val BUFFER_LIST_FIRST = 8L
    }
}

/**
 * Interleaved float sound as little-endian 16-bit stereo at [SAMPLE_RATE], resampled linearly from another rate; the
 * position between two samples carries over from one call to the next.
 */
internal class FloatStereoConverter {
    /** What [convert] wrote last, up to the size it returned. */
    var pcm: ByteArray = ByteArray(0)
        private set
    private var position = 0.0
    private var lastLeft = 0f
    private var lastRight = 0f

    /** Converts the first [count] of [samples], [channels] interleaved at [rate]; the bytes written to [pcm]. */
    fun convert(samples: FloatArray, count: Int, channels: Int, rate: Double): Int {
        val frames = count / channels
        if (frames == 0) return 0
        val step = rate / SAMPLE_RATE
        val capacity = ((frames / step).toInt() + 2) * CHANNELS * 2
        if (pcm.size < capacity) pcm = ByteArray(capacity)
        val right = if (channels > 1) 1 else 0
        var size = 0
        // Frame 0 is the last one of the call before, so that every output lies between two known frames.
        while (position < frames) {
            val index = position.toInt()
            val between = (position - index).toFloat()
            val fromLeft = if (index == 0) lastLeft else samples[(index - 1) * channels]
            val fromRight = if (index == 0) lastRight else samples[(index - 1) * channels + right]
            size = put(size, fromLeft + (samples[index * channels] - fromLeft) * between)
            size = put(size, fromRight + (samples[index * channels + right] - fromRight) * between)
            position += step
        }
        position -= frames
        lastLeft = samples[(frames - 1) * channels]
        lastRight = samples[(frames - 1) * channels + right]
        return size
    }

    private fun put(at: Int, sample: Float): Int {
        val value = (sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt()
        pcm[at] = value.toByte()
        pcm[at + 1] = (value shr 8).toByte()
        return at + 2
    }
}

private fun audioProcesses(): List<AudioProcess> {
    val address = address(PROCESS_OBJECT_LIST)
    val size = IntByReference()
    coreAudio.getFunction("AudioObjectGetPropertyDataSize").invokeInt(arrayOf(SYSTEM_OBJECT, address, 0, null, size))
        .checkStatus("The audio processes' size")
    if (size.value == 0) return emptyList()
    val ids = Memory(size.value.toLong())
    coreAudio.getFunction("AudioObjectGetPropertyData").invokeInt(arrayOf(SYSTEM_OBJECT, address, 0, null, size, ids))
        .checkStatus("The audio processes")
    // One that ended meanwhile answers no more, and is left out.
    return ids.getIntArray(0, size.value / Int.SIZE_BYTES).toList().mapNotNull { id ->
        val pid = intProperty(id, PROCESS_PID) ?: return@mapNotNull null
        AudioProcess(id, pid.toLong(), playing = intProperty(id, PROCESS_IS_RUNNING_OUTPUT) == 1)
    }
}

/** Core Audio's object for process [pid]; 0 while it has none. */
private fun processObject(pid: Long): Int {
    val result = IntByReference()
    coreAudio.getFunction("AudioObjectGetPropertyData").invokeInt(
        arrayOf<Any?>(
            SYSTEM_OBJECT, address(TRANSLATE_PID), Int.SIZE_BYTES, IntByReference(pid.toInt()),
            IntByReference(Int.SIZE_BYTES), result,
        ),
    ).checkStatus("Our audio process")
    return result.value
}

/** The app macOS holds responsible for [pid] (a browser for its audio helper); [pid] itself when it names none. */
private fun responsiblePid(pid: Long): Long {
    val responsible = responsibleFunction?.invokeInt(arrayOf(pid.toInt())) ?: return pid
    return if (responsible > 0) responsible.toLong() else pid
}

/** The name of the outermost app bundle [pid] runs from, else its program's. */
private fun appName(pid: Long): String {
    val command: String = ProcessHandle.of(pid).flatMap { it.info().command() }.orElse(null) ?: return "Process $pid"
    return command.split('/').firstOrNull { it.endsWith(".app") }?.removeSuffix(".app") ?: command.substringAfterLast('/')
}

/** A new `CATapDescription` of [processes], which the caller releases: a stereo mix, heard by nobody else, unmuted. */
private fun tapDescription(processes: TappedProcesses): Pointer = inAutoreleasePool {
    val type = objc("objc_getClass").invokePointer(arrayOf("CATapDescription")) ?: error("macOS has no process taps")
    val init = if (processes.excluded) "initStereoGlobalTapButExcludeProcesses:" else "initStereoMixdownOfProcesses:"
    val description = withProcessArray(processes.processes) { array ->
        val allocated = send(type, "alloc") ?: error("CATapDescription could not be allocated")
        send(allocated, init, array) ?: error("CATapDescription could not be made")
    }
    send(description, "setPrivate:", 1)
    description
}

/** A private device whose only input is [tap]. */
private fun aggregateDevice(tap: Int): Int {
    val tapUid = PointerByReference()
    coreAudio.getFunction("AudioObjectGetPropertyData")
        .invokeInt(arrayOf<Any?>(tap, address(TAP_UID), 0, null, IntByReference(Native.POINTER_SIZE), tapUid))
        .checkStatus("The tap's id")
    val owned = mutableListOf(tapUid.value)
    fun string(text: String): Pointer =
        checkNotNull(cf("CFStringCreateWithCString").invokePointer(arrayOf<Any?>(null, text, UTF8))).also { owned += it }

    fun number(value: Int): Pointer = cfNumber(value).also { owned += it }
    fun dictionary(vararg entries: Pair<String, Pointer>): Pointer {
        val dictionary = checkNotNull(
            cf("CFDictionaryCreateMutable").invokePointer(
                arrayOf(null, 0L, cfGlobal("kCFTypeDictionaryKeyCallBacks"), cfGlobal("kCFTypeDictionaryValueCallBacks")),
            ),
        ).also { owned += it }
        entries.forEach { (key, value) ->
            cf("CFDictionarySetValue").invokeVoid(arrayOf(dictionary, string(key), value))
        }
        return dictionary
    }
    try {
        val taps = cfArray(listOf(dictionary("uid" to tapUid.value, "drift" to number(1)))).also { owned += it }
        val description = dictionary(
            "uid" to string("org.yapyap.tap.${UUID.randomUUID()}"),
            "name" to string("YapYap"),
            "private" to number(1),
            "stacked" to number(0),
            "tapautostart" to number(1),
            "taps" to taps,
        )
        val device = IntByReference()
        coreAudio.getFunction("AudioHardwareCreateAggregateDevice").invokeInt(arrayOf<Any?>(description, device))
            .checkStatus("AudioHardwareCreateAggregateDevice")
        return device.value
    } finally {
        owned.asReversed().forEach(::cfRelease)
    }
}

/** The sample rate at the head of the tap's `AudioStreamBasicDescription`. */
private fun tapSampleRate(tap: Int): Double {
    val format = Memory(STREAM_DESCRIPTION_SIZE)
    coreAudio.getFunction("AudioObjectGetPropertyData")
        .invokeInt(arrayOf<Any?>(tap, address(TAP_FORMAT), 0, null, IntByReference(STREAM_DESCRIPTION_SIZE.toInt()), format))
        .checkStatus("The tap's format")
    return format.getDouble(0).also { check(it > 0) { "The tap has no sample rate" } }
}

private fun intProperty(id: Int, selector: String): Int? {
    val value = IntByReference()
    val status = coreAudio.getFunction("AudioObjectGetPropertyData")
        .invokeInt(arrayOf<Any?>(id, address(selector), 0, null, IntByReference(Int.SIZE_BYTES), value))
    return value.value.takeIf { status == 0 }
}

private fun setObject(id: Int, selector: String, value: Pointer) {
    coreAudio.getFunction("AudioObjectSetPropertyData")
        .invokeInt(arrayOf<Any?>(id, address(selector), 0, null, Native.POINTER_SIZE, PointerByReference(value)))
        .checkStatus("Setting '$selector'")
}

/** An `AudioObjectPropertyAddress` of [selector], in the global scope, for the main element. */
private fun address(selector: String): Memory = Memory(12).apply {
    setInt(0, fourCharCode(selector))
    setInt(4, fourCharCode("glob"))
    setInt(8, 0)
}

private fun fourCharCode(code: String): Int = code.fold(0) { value, char -> (value shl 8) or char.code }

private fun Int.checkStatus(what: String) = check(this == 0) { "$what failed: OSStatus $this" }

/** Runs [block] with [processes] as an `NSArray` of `NSNumber`, which their Core Foundation twins are. */
private fun <T> withProcessArray(processes: List<Int>, block: (Pointer) -> T): T {
    val numbers = processes.map(::cfNumber)
    val array = cfArray(numbers)
    try {
        return block(array)
    } finally {
        cfRelease(array)
        numbers.forEach(::cfRelease)
    }
}

private fun cfNumber(value: Int): Pointer =
    checkNotNull(cf("CFNumberCreate").invokePointer(arrayOf<Any?>(null, CF_NUMBER_SINT32, IntByReference(value))))

private fun cfArray(values: List<Pointer>): Pointer {
    val items = Memory(maxOf(1, values.size).toLong() * Native.POINTER_SIZE)
    values.forEachIndexed { index, value -> items.setPointer(index.toLong() * Native.POINTER_SIZE, value) }
    return checkNotNull(
        cf("CFArrayCreate").invokePointer(arrayOf<Any?>(null, items, values.size.toLong(), cfGlobal("kCFTypeArrayCallBacks"))),
    )
}

private fun cfRelease(value: Pointer) = cf("CFRelease").invokeVoid(arrayOf(value))

private fun <T> inAutoreleasePool(block: () -> T): T {
    val pool = objc("objc_autoreleasePoolPush").invokePointer(arrayOf<Any?>())
    try {
        return block()
    } finally {
        objc("objc_autoreleasePoolPop").invokeVoid(arrayOf(pool))
    }
}

private fun send(receiver: Pointer, selector: String, vararg args: Any): Pointer? {
    val name = objc("sel_registerName").invokePointer(arrayOf(selector))
    return objc("objc_msgSend").invokePointer(arrayOf(receiver, name, *args))
}

private val coreAudio: NativeLibrary by lazy { NativeLibrary.getInstance("CoreAudio") }
private val coreFoundation: NativeLibrary by lazy { NativeLibrary.getInstance("CoreFoundation") }
private val objcRuntime: NativeLibrary by lazy { NativeLibrary.getInstance("objc") }

// Not in Apple's headers; an app's helpers are listed on their own where it is missing.
private val responsibleFunction: Function? by lazy {
    try {
        NativeLibrary.getInstance("System").getFunction("responsibility_get_pid_responsible_for_pid")
    } catch (_: UnsatisfiedLinkError) {
        null
    }
}

private fun cf(name: String): Function = coreFoundation.getFunction(name)

private fun cfGlobal(name: String): Pointer = coreFoundation.getGlobalVariableAddress(name)

private fun objc(name: String): Function = objcRuntime.getFunction(name)

private const val SYSTEM_OBJECT = 1
private const val PROCESS_OBJECT_LIST = "prs#"
private const val TRANSLATE_PID = "id2p"
private const val PROCESS_PID = "ppid"
private const val PROCESS_IS_RUNNING_OUTPUT = "piro"
private const val TAP_UID = "tuid"
private const val TAP_DESCRIPTION = "tdsc"
private const val TAP_FORMAT = "tfmt"
private const val STREAM_DESCRIPTION_SIZE = 40L
private const val CF_NUMBER_SINT32 = 3L
private const val UTF8 = 0x08000100
