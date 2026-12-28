@file:OptIn(ExperimentalForeignApi::class, InternalCoroutinesApi::class)

package org.yapyap.media

import WebRTC.RTCCVPixelBuffer
import WebRTC.RTCVideoCapturer
import WebRTC.RTCVideoCapturerDelegateProtocol
import WebRTC.RTCVideoFrame
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import platform.CoreGraphics.CGRectMake
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSProcessInfo
import platform.ReplayKit.RPSystemBroadcastPickerView
import platform.UIKit.UIApplication
import platform.UIKit.UIButton
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.posix.AF_UNIX
import platform.posix.POLLIN
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.listen
import platform.posix.memcpy
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.socket
import platform.posix.unlink
import platform.posix.write
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The whole phone's screen, which iOS hands only to a broadcast extension (iosApp/BroadcastExtension), a process of its
 * own: the system's picker starts it, and it connects to a socket in the app group's directory and sends the frames,
 * already at the size and rate asked for. libwebrtc encodes them here, as every other video.
 *
 * The wire between the two, in the phone's byte order, both sides coming from one build: we answer the connection with
 * the format (longest side, shortest side, frame rate; a side of 0 is the screen's own), each an Int32; the extension
 * sends each frame as width, height, rotation and pixel format, each an Int32, then its luma plane and its interleaved
 * chroma plane without padding. Either side ends the share by closing the connection.
 */
internal class ScreenBroadcast(private val config: MediaConfig) : AutoCloseable {
    private val socketPath: String? = appGroup()?.let { group ->
        NSFileManager.defaultManager.containerURLForSecurityApplicationGroupIdentifier(group)?.path?.let { "$it/$SOCKET_NAME" }
    }?.takeIf { it.encodeToByteArray().size < MAX_SOCKET_PATH }

    /** Whether this build can share the screen: signed into its app group, without which the two never meet. */
    val available: Boolean get() = socketPath != null

    private val lock = SynchronizedObject()

    // The pick that counts, a newer one ending the one before; and the connection it brought, until [start] takes it.
    private var newestPick = 0
    private var connection: Int? = null
    private var closed = false

    // Each reads until its connection ends, which cancelling would not interrupt, so nothing cancels them.
    private val readers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One pick at a time has the socket.
    private val listening = Mutex()

    /**
     * Shows the system's picker and waits for the extension to connect. iOS does not say when the user dismisses the
     * picker, so that ends with [MediaConfig.pickerTimeout], or as soon as they try again.
     */
    suspend fun pick() {
        val pick = synchronized(lock) {
            if (closed) throw ScreenPickCancelledException()
            dropConnection()
            ++newestPick
        }
        listening.withLock {
            val server = listenAt(checkNotNull(socketPath) { "No app group to share the screen through" })
            try {
                val shown = withContext(Dispatchers.Main) { showPicker() }
                try {
                    withTimeoutOrNull(config.pickerTimeout) { awaitConnection(server, pick) }
                        ?: throw ScreenPickCancelledException()
                } catch (e: Exception) {
                    // It may have connected just as the wait ended.
                    synchronized(lock) { if (newestPick == pick) dropConnection() }
                    throw e
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) { shown.removeFromSuperview() }
                }
            } finally {
                close(server)
                unlink(socketPath)
            }
        }
    }

    /** Returns once the extension connected to [server], its [connection] kept for [start]. */
    private suspend fun awaitConnection(server: Int, pick: Int) = withContext(Dispatchers.IO) {
        var connected = -1
        while (connected < 0) {
            ensureActive()
            if (synchronized(lock) { closed || newestPick != pick }) throw ScreenPickCancelledException()
            if (awaitReadable(server, ACCEPT_POLL)) connected = accept(server, null, null)
        }
        synchronized(lock) {
            if (closed || newestPick != pick) {
                close(connected)
                throw ScreenPickCancelledException()
            }
            connection = connected
        }
    }

    /**
     * Has the picked screen sent to [frames] at [format], one that stands still while [still] says so; the returned call
     * ends the share. [ended] runs when the user ends it from the system's controls.
     */
    fun start(
        format: VideoFormat,
        frames: RTCVideoCapturerDelegateProtocol,
        still: StillPicture,
        ended: () -> Unit,
    ): () -> Unit {
        val connected = synchronized(lock) { connection.also { connection = null } } ?: throw ScreenPickCancelledException()
        val size = format.maxSize
        val request = intArrayOf(
            size?.let { maxOf(it.width, it.height) } ?: 0,
            size?.let { minOf(it.width, it.height) } ?: 0,
            format.frameRate ?: VideoFormat.MAX_FRAME_RATE,
        )
        noSignalOnWrite(connected)
        val sent = request.usePinned { write(connected, it.addressOf(0), REQUEST_BYTES.convert()) }
        if (sent != REQUEST_BYTES.toLong()) {
            close(connected)
            error("The screen broadcast went away")
        }
        // Closed by the reader alone, so that nothing reads a descriptor that has become another file's.
        readers.launch {
            try {
                BroadcastReader(connected, frames, still).run()
            } catch (e: IllegalArgumentException) {
                logBroken(e)
            } catch (e: IllegalStateException) {
                logBroken(e)
            } finally {
                close(connected)
                ended()
            }
        }
        return { shutdown(connected, SHUT_RDWR) }
    }

    private fun logBroken(error: Exception) = AppLog.warn(
        component = LogComponent.MEDIA,
        event = LogEvent.MEDIA_SOURCE_FAILED,
        message = "The screen broadcast sent something unreadable",
        fields = mapOf("error" to error.message.orEmpty()),
    )

    /** Ends no share that runs: closing its track does. */
    override fun close() = synchronized(lock) {
        closed = true
        dropConnection()
    }

    private fun dropConnection() {
        connection?.let { close(it) }
        connection = null
    }

    private companion object {
        const val SOCKET_NAME = "screen"

        /** `sockaddr_un.sun_path`, its closing zero included. */
        const val MAX_SOCKET_PATH = 104
        const val REQUEST_BYTES = 3 * Int.SIZE_BYTES
        val ACCEPT_POLL = 200.milliseconds
    }
}

/** Reads the extension's frames from [connection] until it closes, handing each to [frames]. */
internal class BroadcastReader(
    private val connection: Int,
    private val frames: RTCVideoCapturerDelegateProtocol,
    private val still: StillPicture,
) {
    private val capturer = RTCVideoCapturer(delegate = frames)
    private var plane = ByteArray(0)

    // Written in turn. The encoder works on a frame or two at a time, and buffers made per frame would live until the
    // next garbage collection, which does not see how large they are.
    private var buffers = emptyList<CVPixelBufferRef>()
    private var shape: List<Int> = emptyList()
    private var next = 0

    fun run() {
        try {
            var last: Pair<RTCCVPixelBuffer, Int>? = null
            while (true) {
                if (awaitReadable(connection, REPEAT_AFTER)) {
                    last = readFrame() ?: return
                    still.sendAgain()
                }
                // iOS sends nothing while the screen stands still; the picture still has to get sharp, and whoever
                // starts watching then needs it.
                if (still.goesOut) last?.let { (buffer, rotation) -> deliver(buffer, rotation) }
            }
        } finally {
            buffers.forEach { CVPixelBufferRelease(it) }
        }
    }

    private fun deliver(buffer: RTCCVPixelBuffer, rotation: Int) {
        val now = (NSProcessInfo.processInfo.systemUptime * 1_000_000_000).toLong()
        frames.capturer(capturer, didCaptureVideoFrame = RTCVideoFrame(buffer, rotation.toLong(), now))
    }

    /** The next frame and its rotation; null once the extension is gone. */
    private fun readFrame(): Pair<RTCCVPixelBuffer, Int>? {
        val header = IntArray(4)
        if (!header.usePinned { readFully(it.addressOf(0).reinterpret(), 4 * Int.SIZE_BYTES) }) return null
        val (width, height, rotation, pixelFormat) = header
        require(width in 2..MAX_SIDE && height in 2..MAX_SIDE && width % 2 == 0 && height % 2 == 0) {
            "A broadcast frame of ${width}x$height"
        }
        val buffer = nextBuffer(width, height, pixelFormat)
        CVPixelBufferLockBaseAddress(buffer, 0u)
        try {
            if (!readPlane(buffer, 0, width, height) || !readPlane(buffer, 1, width, height / 2)) return null
        } finally {
            CVPixelBufferUnlockBaseAddress(buffer, 0u)
        }
        return RTCCVPixelBuffer(pixelBuffer = buffer) to rotation
    }

    private fun readPlane(buffer: CVPixelBufferRef, index: Int, rowBytes: Int, rows: Int): Boolean {
        if (plane.size < rowBytes * rows) plane = ByteArray(rowBytes * rows)
        val into = checkNotNull(CVPixelBufferGetBaseAddressOfPlane(buffer, index.convert())).reinterpret<ByteVar>()
        val stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, index.convert()).toLong()
        return plane.usePinned { pinned ->
            if (!readFully(pinned.addressOf(0), rowBytes * rows)) return@usePinned false
            for (row in 0 until rows) memcpy(into + row * stride, pinned.addressOf(row * rowBytes), rowBytes.convert())
            true
        }
    }

    private fun nextBuffer(width: Int, height: Int, pixelFormat: Int): CVPixelBufferRef {
        val wanted = listOf(width, height, pixelFormat)
        if (shape != wanted) {
            buffers.forEach { CVPixelBufferRelease(it) }
            buffers = List(BUFFERS) { create(width, height, pixelFormat) }
            shape = wanted
        }
        next = (next + 1) % BUFFERS
        return buffers[next]
    }

    private fun create(width: Int, height: Int, pixelFormat: Int): CVPixelBufferRef = memScoped {
        val created = alloc<CVPixelBufferRefVar>()
        val status = CVPixelBufferCreate(null, width.convert(), height.convert(), pixelFormat.toUInt(), null, created.ptr)
        checkNotNull(created.value.takeIf { status == 0 }) { "No buffer for a broadcast frame: $status" }
    }

    private fun readFully(into: CPointer<ByteVar>, count: Int): Boolean {
        var done = 0
        while (done < count) {
            val got = read(connection, into + done, (count - done).convert())
            if (got <= 0) return false
            done += got.toInt()
        }
        return true
    }

    private companion object {
        const val BUFFERS = 4
        const val MAX_SIDE = 8192
        val REPEAT_AFTER = 1_000.milliseconds
    }
}

/** The app group this build shares with its broadcast extension, from the Info.plist. */
private fun appGroup(): String? =
    (NSBundle.mainBundle.objectForInfoDictionaryKey("YapYapAppGroup") as? String)?.takeIf { it.isNotBlank() }

/**
 * Opens the system's broadcast picker, on our extension. Only the user's tap on its button does, by Apple's design, so the
 * button is put into the window unseen and pressed for the tap that brought us here. The caller takes the view away.
 */
private fun showPicker(): RPSystemBroadcastPickerView {
    val window = UIApplication.sharedApplication.connectedScenes.filterIsInstance<UIWindowScene>()
        .flatMap { it.windows }.filterIsInstance<UIWindow>().firstOrNull { it.isKeyWindow() }
    val picker = RPSystemBroadcastPickerView(frame = CGRectMake(0.0, 0.0, 1.0, 1.0)).apply {
        preferredExtension = "${NSBundle.mainBundle.bundleIdentifier}.Broadcast"
        showsMicrophoneButton = false
        alpha = 0.02
    }
    checkNotNull(window) { "No window to show the broadcast picker over" }.addSubview(picker)
    picker.subviews.filterIsInstance<UIButton>().firstOrNull()?.sendActionsForControlEvents(UIControlEventTouchUpInside)
    return picker
}

/** A socket listening at [path], replacing what an earlier run left there. */
private fun listenAt(path: String): Int {
    unlink(path)
    val server = socket(AF_UNIX, SOCK_STREAM, 0)
    check(server >= 0) { "No socket for the screen broadcast: errno $errno" }
    // sockaddr_un: its length, its family, then the path.
    val address = ByteArray(2 + 104)
    address[0] = address.size.toByte()
    address[1] = AF_UNIX.toByte()
    path.encodeToByteArray().copyInto(address, destinationOffset = 2)
    val bound = address.usePinned { bind(server, it.addressOf(0).reinterpret(), address.size.convert()) }
    if (bound != 0 || listen(server, 1) != 0) {
        val error = errno
        close(server)
        error("The screen broadcast's socket could not listen: errno $error")
    }
    return server
}

/** Whether [descriptor] has something to read (or its end) within [timeout]. */
private fun awaitReadable(descriptor: Int, timeout: Duration): Boolean = memScoped {
    val waiting = alloc<pollfd>()
    waiting.fd = descriptor
    waiting.events = POLLIN.convert()
    poll(waiting.ptr, 1u, timeout.inWholeMilliseconds.toInt()) > 0
}

/** A write to a closed connection then fails instead of ending the app. */
private fun noSignalOnWrite(descriptor: Int) {
    intArrayOf(1).usePinned {
        setsockopt(descriptor, SOL_SOCKET, SO_NOSIGPIPE, it.addressOf(0), Int.SIZE_BYTES.convert())
    }
}
