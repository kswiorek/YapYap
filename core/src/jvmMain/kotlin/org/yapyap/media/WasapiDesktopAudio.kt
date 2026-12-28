package org.yapyap.media

import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Desktop sound on Windows through WASAPI process loopback (`AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK`, Windows
 * 10 build 20348 and later, so Windows 11): one capture of a process tree, either everything except ours
 * (`PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE` with our id) or one app's (`INCLUDE`, with its id). Older
 * Windows refuses the activation, and [start] throws. Only one process tree can be left out, so another YapYap
 * running on the same desktop is still captured in [DesktopAudio.AllButOurs]. The app list is the default output's audio sessions. All COM
 * runs on the calling thread (apps) or the capture's own thread, each in the multithreaded apartment.
 */
internal class WasapiDesktopAudio(private val config: MediaConfig) : DesktopAudioCapture {
    override fun apps(own: ProcessHandle): List<AudioApp> = inComApartment {
        sessionProcessIds()
            .filter { it != 0L && !isYapYap(it, own) }
            .distinct()
            .map { pid -> AudioApp(AudioAppId(pid.toString()), processName(pid)) }
            .sortedBy { it.name.lowercase() }
    }

    override fun start(
        target: DesktopAudio,
        own: ProcessHandle,
        ended: () -> Unit,
        blocks: (ByteArray) -> Unit,
    ): AutoCloseable {
        val (pid, mode) = when (target) {
            DesktopAudio.AllButOurs -> own.pid() to PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE
            is DesktopAudio.App -> (target.app.value.toLongOrNull()
                ?: error("Not a process id: ${target.app.value}")) to
                    PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE
        }
        return LoopbackCapture(pid.toInt(), mode, ended, blocks, config)
    }
}

/** One process-loopback capture on a thread of its own, feeding a [BlockMixer]. */
private class LoopbackCapture(
    pid: Int,
    mode: Int,
    private val ended: () -> Unit,
    blocks: (ByteArray) -> Unit,
    private val config: MediaConfig,
) : AutoCloseable {
    private val mixer = BlockMixer(blocks, config)
    private val input = mixer.input()
    private val started = CompletableFuture<Unit>()

    @Volatile
    private var running = true

    private val thread = Thread({ run(pid, mode) }, "wasapi-loopback").apply {
        isDaemon = true
        start()
    }

    init {
        try {
            started.get(config.wasapiActivationTimeout.inWholeSeconds + 5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            close()
            throw (e as? ExecutionException)?.cause ?: e
        }
    }

    private fun run(pid: Int, mode: Int) {
        try {
            inComApartment {
                // The handler stays referenced while the client lives: the system may still call it.
                val activation = activateLoopbackClient(pid, mode, config)
                val client = checkNotNull(activation.client) { "Process loopback activation gave no client" }
                try {
                    capture(client)
                } finally {
                    client.release()
                }
            }
        } catch (e: Throwable) {
            if (!started.completeExceptionally(e)) {
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Desktop sound capture stopped",
                    fields = mapOf("error" to e.toString()),
                )
                ended()
            }
        }
    }

    private fun capture(client: Pointer) {
        val format = Memory(WAVEFORMATEX_SIZE).apply {
            clear()
            setShort(0, WAVE_FORMAT_PCM)
            setShort(2, CHANNELS.toShort())
            setInt(4, SAMPLE_RATE)
            setInt(8, SAMPLE_RATE * CHANNELS * 2)
            setShort(12, (CHANNELS * 2).toShort())
            setShort(14, 16)
        }
        val flags = AUDCLNT_STREAMFLAGS_LOOPBACK or AUDCLNT_STREAMFLAGS_EVENTCALLBACK or
                AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM or AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY
        client.call(
            IAUDIOCLIENT_INITIALIZE,
            AUDCLNT_SHAREMODE_SHARED,
            flags,
            config.wasapiBufferDuration.inWholeNanoseconds / 100,
            0L,
            format,
            null,
        )
            .check("IAudioClient::Initialize")
        val event = kernel32.getFunction("CreateEventW").invokePointer(arrayOf(null, 0, 0, null))
            ?: error("CreateEventW failed")
        try {
            client.call(IAUDIOCLIENT_SET_EVENT_HANDLE, event).check("IAudioClient::SetEventHandle")
            val captureRef = PointerByReference()
            client.call(IAUDIOCLIENT_GET_SERVICE, guid(IID_IAUDIOCAPTURECLIENT), captureRef)
                .check("IAudioClient::GetService")
            val captureClient = captureRef.value
            try {
                client.call(IAUDIOCLIENT_START).check("IAudioClient::Start")
                started.complete(Unit)
                drain(captureClient, event)
                client.call(IAUDIOCLIENT_STOP)
            } finally {
                captureClient.release()
            }
        } finally {
            kernel32.getFunction("CloseHandle").invokeInt(arrayOf(event))
        }
    }

    private fun drain(captureClient: Pointer, event: Pointer) {
        val waitForEvent = kernel32.getFunction("WaitForSingleObject")
        val packet = IntByReference()
        val data = PointerByReference()
        val frames = IntByReference()
        val bufferFlags = IntByReference()
        var chunk = ByteArray(0)
        while (running) {
            waitForEvent.invokeInt(arrayOf(event, config.wasapiWait.inWholeMilliseconds.toInt()))
            while (running) {
                captureClient.call(IAUDIOCAPTURECLIENT_GET_NEXT_PACKET_SIZE, packet).check("GetNextPacketSize")
                if (packet.value == 0) break
                captureClient.call(IAUDIOCAPTURECLIENT_GET_BUFFER, data, frames, bufferFlags, null, null)
                    .check("GetBuffer")
                val size = frames.value * CHANNELS * 2
                if (chunk.size < size) chunk = ByteArray(size)
                if (bufferFlags.value and AUDCLNT_BUFFERFLAGS_SILENT != 0) {
                    chunk.fill(0, 0, size)
                } else {
                    data.value.read(0, chunk, 0, size)
                }
                captureClient.call(IAUDIOCAPTURECLIENT_RELEASE_BUFFER, frames.value).check("ReleaseBuffer")
                input.write(chunk, size)
            }
        }
    }

    override fun close() {
        running = false
        if (Thread.currentThread() != thread) thread.join()
        input.close()
        mixer.close()
    }
}

/**
 * Activates an IAudioClient on the process-loopback virtual device for [pid]'s tree in [mode]. The activation is
 * asynchronous: libraries call back on an agile completion handler, built here as a bare COM object.
 */
private fun activateLoopbackClient(pid: Int, mode: Int, config: MediaConfig): CompletionHandler {
    val params = Memory(ACTIVATION_PARAMS_SIZE).apply {
        setInt(0, AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK)
        setInt(4, pid)
        setInt(8, mode)
    }
    val propVariant = Memory(PROPVARIANT_SIZE).apply {
        clear()
        setShort(0, VT_BLOB)
        setInt(8, ACTIVATION_PARAMS_SIZE.toInt())
        setPointer(8L + Native.POINTER_SIZE, params)
    }
    val handler = CompletionHandler()
    val operation = PointerByReference()
    val activate =
        NativeLibrary.getInstance("Mmdevapi").getFunction("ActivateAudioInterfaceAsync", Function.ALT_CONVENTION)
    activate.invokeInt(
        arrayOf(
            VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
            guid(IID_IAUDIOCLIENT),
            propVariant,
            handler.self,
            operation
        )
    )
        .check("ActivateAudioInterfaceAsync")
    try {
        check(
            handler.done.await(
                config.wasapiActivationTimeout.inWholeSeconds,
                TimeUnit.SECONDS
            )
        ) { "Process loopback activation timed out" }
        handler.result.check("Process loopback activation")
        return handler
    } finally {
        operation.value?.release()
    }
}

/** `IActivateAudioInterfaceCompletionHandler`, agile; lives until its activation completes. */
private class CompletionHandler {
    val done = CountDownLatch(1)

    @Volatile
    var result: Int = E_FAIL

    @Volatile
    var client: Pointer? = null

    private val queryInterface = QueryInterface { self, riid, ppv ->
        val wanted = riid.getByteArray(0, GUID_SIZE)
        if (KNOWN_IIDS.any { it.contentEquals(wanted) }) {
            ppv.setPointer(0, self)
            S_OK
        } else {
            ppv.setPointer(0, null)
            E_NOINTERFACE
        }
    }
    private val addRef = RefCount { 1 }
    private val release = RefCount { 1 }
    private val activateCompleted = ActivateCompleted { _, operation ->
        try {
            val hr = IntByReference()
            val unknown = PointerByReference()
            val got = operation.call(IACTIVATEOPERATION_GET_ACTIVATE_RESULT, hr, unknown)
            result = if (got < 0) got else hr.value
            if (result >= 0) client = unknown.value
        } finally {
            done.countDown()
        }
        S_OK
    }

    private val vtable = Memory(4L * Native.POINTER_SIZE).apply {
        setPointer(0, CallbackReference.getFunctionPointer(queryInterface))
        setPointer(1L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(addRef))
        setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(release))
        setPointer(3L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(activateCompleted))
    }
    val self: Memory = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, vtable) }

    private companion object {
        val KNOWN_IIDS = listOf(IID_IUNKNOWN, IID_IAGILEOBJECT, IID_ICOMPLETIONHANDLER).map { guidBytes(it) }
    }
}

/** The process ids of the default output's audio sessions. */
private fun sessionProcessIds(): List<Long> {
    val enumeratorRef = PointerByReference()
    ole32.getFunction("CoCreateInstance", Function.ALT_CONVENTION)
        .invokeInt(
            arrayOf(
                guid(CLSID_MMDEVICEENUMERATOR),
                null,
                CLSCTX_ALL,
                guid(IID_IMMDEVICEENUMERATOR),
                enumeratorRef
            )
        )
        .check("CoCreateInstance(MMDeviceEnumerator)")
    val enumerator = enumeratorRef.value
    try {
        val deviceRef = PointerByReference()
        enumerator.call(IMMDEVICEENUMERATOR_GET_DEFAULT_AUDIO_ENDPOINT, E_RENDER, E_MULTIMEDIA, deviceRef)
            .check("GetDefaultAudioEndpoint")
        val device = deviceRef.value
        try {
            val managerRef = PointerByReference()
            device.call(IMMDEVICE_ACTIVATE, guid(IID_IAUDIOSESSIONMANAGER2), CLSCTX_ALL, null, managerRef)
                .check("IMMDevice::Activate")
            val manager = managerRef.value
            try {
                val sessionsRef = PointerByReference()
                manager.call(IAUDIOSESSIONMANAGER2_GET_SESSION_ENUMERATOR, sessionsRef).check("GetSessionEnumerator")
                val sessions = sessionsRef.value
                try {
                    val count = IntByReference()
                    sessions.call(IAUDIOSESSIONENUMERATOR_GET_COUNT, count).check("GetCount")
                    return (0 until count.value).mapNotNull { index -> sessionProcessId(sessions, index) }
                } finally {
                    sessions.release()
                }
            } finally {
                manager.release()
            }
        } finally {
            device.release()
        }
    } finally {
        enumerator.release()
    }
}

private fun sessionProcessId(sessions: Pointer, index: Int): Long? {
    val controlRef = PointerByReference()
    if (sessions.call(IAUDIOSESSIONENUMERATOR_GET_SESSION, index, controlRef) < 0) return null
    val control = controlRef.value
    try {
        val control2Ref = PointerByReference()
        if (control.call(IUNKNOWN_QUERY_INTERFACE, guid(IID_IAUDIOSESSIONCONTROL2), control2Ref) < 0) return null
        val control2 = control2Ref.value
        try {
            val pid = IntByReference()
            if (control2.call(IAUDIOSESSIONCONTROL2_GET_PROCESS_ID, pid) < 0) return null
            return pid.value.toLong() and 0xFFFFFFFFL
        } finally {
            control2.release()
        }
    } finally {
        control.release()
    }
}

private fun processName(pid: Long): String {
    val command: String? = ProcessHandle.of(pid).flatMap { it.info().command() }.orElse(null)
    return command?.substringAfterLast('\\')?.substringAfterLast('/')?.removeSuffix(".exe")?.removeSuffix(".EXE")
        ?: "Process $pid"
}

/** Runs [block] with COM initialised for this thread in the multithreaded apartment. */
private fun <T> inComApartment(block: () -> T): T {
    val hr = ole32.getFunction("CoInitializeEx", Function.ALT_CONVENTION).invokeInt(arrayOf(null, COINIT_MULTITHREADED))
    // S_FALSE: already initialised here, still to be balanced; RPC_E_CHANGED_MODE: another apartment, left alone.
    val owned = hr == S_OK || hr == S_FALSE
    if (!owned && hr != RPC_E_CHANGED_MODE) hr.check("CoInitializeEx")
    try {
        return block()
    } finally {
        if (owned) ole32.getFunction("CoUninitialize", Function.ALT_CONVENTION).invokeVoid(arrayOf())
    }
}

/** Calls this COM object's method at vtable [index], with the object itself as the first argument. */
private fun Pointer.call(index: Int, vararg args: Any?): Int {
    val method = getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE)
    return Function.getFunction(method, Function.ALT_CONVENTION).invokeInt(arrayOf(this, *args))
}

private fun Pointer.release() {
    call(IUNKNOWN_RELEASE)
}

private fun Int.check(what: String): Int {
    if (this < 0) error("$what failed: HRESULT 0x${toUInt().toString(16)}")
    return this
}

private fun guid(text: String): Memory = Memory(GUID_SIZE.toLong()).apply { write(0, guidBytes(text), 0, GUID_SIZE) }

/** A GUID's in-memory bytes: the first three groups little-endian, the last two as written. */
private fun guidBytes(text: String): ByteArray {
    val hex = text.replace("-", "")
    fun group(from: Int, bytes: Int) =
        (0 until bytes).map { hex.substring(from + 2 * it, from + 2 * it + 2).toInt(16).toByte() }
    return (group(0, 4).reversed() + group(8, 2).reversed() + group(12, 2).reversed() + group(16, 8)).toByteArray()
}

private val ole32: NativeLibrary by lazy { NativeLibrary.getInstance("Ole32") }
private val kernel32: NativeLibrary by lazy { NativeLibrary.getInstance("Kernel32") }

internal fun interface QueryInterface : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, riid: Pointer, ppv: Pointer): Int
}

internal fun interface RefCount : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer): Int
}

internal fun interface ActivateCompleted : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, operation: Pointer): Int
}

private const val VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK = "VAD\\Process_Loopback"
private const val IID_IUNKNOWN = "00000000-0000-0000-C000-000000000046"
private const val IID_IAGILEOBJECT = "94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90"
private const val IID_ICOMPLETIONHANDLER = "41D949AB-9862-444A-80F6-C261334DA5EB"
private const val IID_IAUDIOCLIENT = "1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"
private const val IID_IAUDIOCAPTURECLIENT = "C8ADBD64-E71E-48a0-A4DE-185C395CD317"
private const val CLSID_MMDEVICEENUMERATOR = "BCDE0395-E52F-467C-8E3D-C4579291692E"
private const val IID_IMMDEVICEENUMERATOR = "A95664D2-9614-4F35-A746-DE8DB63617E6"
private const val IID_IAUDIOSESSIONMANAGER2 = "77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F"
private const val IID_IAUDIOSESSIONCONTROL2 = "bfb7ff88-7239-4fc9-8fa2-07c950be9c6d"

private const val IUNKNOWN_QUERY_INTERFACE = 0
private const val IUNKNOWN_RELEASE = 2
private const val IACTIVATEOPERATION_GET_ACTIVATE_RESULT = 3
private const val IAUDIOCLIENT_INITIALIZE = 3
private const val IAUDIOCLIENT_START = 10
private const val IAUDIOCLIENT_STOP = 11
private const val IAUDIOCLIENT_SET_EVENT_HANDLE = 13
private const val IAUDIOCLIENT_GET_SERVICE = 14
private const val IAUDIOCAPTURECLIENT_GET_BUFFER = 3
private const val IAUDIOCAPTURECLIENT_RELEASE_BUFFER = 4
private const val IAUDIOCAPTURECLIENT_GET_NEXT_PACKET_SIZE = 5
private const val IMMDEVICEENUMERATOR_GET_DEFAULT_AUDIO_ENDPOINT = 4
private const val IMMDEVICE_ACTIVATE = 3
private const val IAUDIOSESSIONMANAGER2_GET_SESSION_ENUMERATOR = 5
private const val IAUDIOSESSIONENUMERATOR_GET_COUNT = 3
private const val IAUDIOSESSIONENUMERATOR_GET_SESSION = 4
private const val IAUDIOSESSIONCONTROL2_GET_PROCESS_ID = 14

private const val S_OK = 0
private const val S_FALSE = 1
private const val E_FAIL = 0x80004005.toInt()
private const val E_NOINTERFACE = 0x80004002.toInt()
private const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
private const val COINIT_MULTITHREADED = 0
private const val CLSCTX_ALL = 0x17
private const val E_RENDER = 0
private const val E_MULTIMEDIA = 1
private const val VT_BLOB: Short = 65
private const val GUID_SIZE = 16
private const val AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK = 1
private const val PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE = 0
private const val PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE = 1
private const val ACTIVATION_PARAMS_SIZE = 12L
private val PROPVARIANT_SIZE = 8L + 2L * Native.POINTER_SIZE
private const val WAVEFORMATEX_SIZE = 18L
private const val WAVE_FORMAT_PCM: Short = 1
private const val AUDCLNT_SHAREMODE_SHARED = 0
private const val AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000
private const val AUDCLNT_STREAMFLAGS_EVENTCALLBACK = 0x00040000
private const val AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000
private const val AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = 0x80000000.toInt()
private const val AUDCLNT_BUFFERFLAGS_SILENT = 0x2
