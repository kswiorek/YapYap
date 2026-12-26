package org.yapyap.media

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.view.Display
import android.view.Surface
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.media.AndroidVideoTrack
import kotlinx.coroutines.CompletableDeferred
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerationAndroid.CaptureFormat
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame as NativeFrame
import org.webrtc.VideoSource
import org.webrtc.VideoSource.AspectRatio
import org.webrtc.YuvHelper
import org.yapyap.protocol.envelopes.SourceKind
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * The system's leave to record the screen, which only the app can ask for: it takes an activity on screen, and Android
 * then wants a `mediaProjection` foreground service running before the recording starts.
 */
public interface ScreenCaptureAccess {
    /**
     * Shows the system's dialog and returns its grant once the foreground service runs with it, or null when the user
     * dismissed it. A grant is good for one recording.
     */
    public suspend fun ask(): Intent?

    /** The recording [ask] was for is over. */
    public fun ended()
}

/**
 * The phone's cameras and its screen as local video tracks on [factory] (docs/modules/av/design.md §8.2). Frames stay GPU
 * textures from the camera or the screen to the encoder.
 */
internal class AndroidVideoCapture(
    private val context: Context,
    private val factory: PeerConnectionFactory,
    private val egl: EglBase,
    private val screenAccess: ScreenCaptureAccess?,
) {
    private val cameras = Camera2Enumerator(context)

    /** The front camera first, which a call starts with. */
    fun cameras(): List<MediaDevice> = cameras.deviceNames.map { name ->
        val facing = when {
            cameras.isFrontFacing(name) -> CameraFacing.FRONT
            cameras.isBackFacing(name) -> CameraFacing.BACK
            else -> null
        }
        MediaDevice(
            id = MediaDeviceId(CAMERA_PREFIX + name),
            kind = MediaDeviceKind.CAMERA,
            label = if (facing == null) name else "",
            facing = facing,
        )
    }.sortedBy { it.facing != CameraFacing.FRONT }

    /** The whole screen or one app, which the system's dialog asks. */
    fun screens(): List<MediaDevice> =
        if (screenAccess == null) emptyList()
        else listOf(MediaDevice(SCREEN, MediaDeviceKind.SCREEN, label = "", systemPicker = true))

    suspend fun open(device: MediaDeviceId, format: VideoFormat, ended: () -> Unit): WebRtcMedia.VideoTrack = when {
        device == SCREEN && screenAccess != null -> openScreen(screenAccess, format, ended)
        device.value.startsWith(CAMERA_PREFIX) -> openCamera(device, format, ended)
        else -> throw MediaDeviceGoneException(device)
    }

    private suspend fun openCamera(device: MediaDeviceId, format: VideoFormat, ended: () -> Unit): AndroidVideoTrack {
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "No permission to use the camera"
        }
        val name = device.value.removePrefix(CAMERA_PREFIX)
        if (name !in cameras.deviceNames) throw MediaDeviceGoneException(device)
        val events = CameraEvents(ended)
        val capture = Capture(cameras.createCapturer(name, events), SourceKind.CAMERA, ::UprightFrames)
        try {
            val size = captureFormat(cameras.getSupportedFormats(name).orEmpty(), format)
            capture.capturer.startCapture(size.width, size.height, format.frameRate)
            events.started.await()
            return capture.track()
        } catch (e: Throwable) {
            capture.close()
            throw e
        }
    }

    private suspend fun openScreen(
        access: ScreenCaptureAccess,
        format: VideoFormat,
        ended: () -> Unit,
    ): AndroidVideoTrack {
        val grant = access.ask() ?: throw ScreenPickCancelledException()
        try {
            val capture = Capture(ScreenRecorder(grant, format.maxSize, ended), SourceKind.SCREEN) { it }
            try {
                capture.capturer.startCapture(0, 0, format.frameRate)
                // The system records at whatever rate it draws.
                capture.source.adaptOutputFormat(AspectRatio.UNDEFINED, null, AspectRatio.UNDEFINED, null, format.frameRate)
                return capture.track {
                    capture.close()
                    access.ended()
                }
            } catch (e: Throwable) {
                capture.close()
                throw e
            }
        } catch (e: Throwable) {
            access.ended()
            throw e
        }
    }

    /** [capturer] feeding a video source of [role], its frames passing through [frames] on the way. */
    private inner class Capture(
        val capturer: VideoCapturer,
        private val role: SourceKind,
        frames: (CapturerObserver) -> CapturerObserver,
    ) {
        private val textures = SurfaceTextureHelper.create("capture-${role.trackId}", egl.eglBaseContext)
        val source: VideoSource = factory.createVideoSource(role == SourceKind.SCREEN)

        init {
            capturer.initialize(textures, context, frames(source.capturerObserver))
        }

        fun track(onClose: () -> Unit = ::close): AndroidVideoTrack =
            AndroidVideoTrack(factory.createVideoTrack(role.trackId, source), onClose)

        fun close() {
            capturer.stopCapture()
            capturer.dispose()
            source.dispose()
            textures.dispose()
        }
    }

    private companion object {
        const val CAMERA_PREFIX = "camera:"
        val SCREEN = MediaDeviceId("screen:0")
    }
}

/**
 * Records the screen, or the app the user picked, into textures at its own size within [most], and follows it as the phone
 * turns by resizing the one virtual display: Android 14 ends a recording that asks for a second, as libwebrtc's own
 * capturer does. [ended] is called when the system stops the recording. Everything runs on the textures' thread.
 */
private class ScreenRecorder(
    private val grant: Intent,
    private val most: VideoSize?,
    private val ended: () -> Unit,
) : VideoCapturer {
    private lateinit var textures: SurfaceTextureHelper
    private lateinit var context: Context
    private lateinit var observer: CapturerObserver
    private val displays by lazy { context.getSystemService(DisplayManager::class.java) }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null

    private val events = object : MediaProjection.Callback() {
        override fun onStop() = ended()

        /** From Android 14, for one app as for the whole screen. */
        override fun onCapturedContentResize(width: Int, height: Int) = resize(VideoSize(width, height))
    }

    private val turns = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) resize(screenSize())
        }
    }

    override fun initialize(textures: SurfaceTextureHelper, context: Context, observer: CapturerObserver) {
        this.textures = textures
        this.context = context
        this.observer = observer
    }

    /** The size is the screen's own; [width] and [height] are unused. */
    override fun startCapture(width: Int, height: Int, framerate: Int) = onThread {
        val recording = checkNotNull(
            context.getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, grant),
        ) { "Android gave no recording for the grant" }
        projection = recording
        recording.registerCallback(events, textures.handler)
        val size = fitted(screenSize(), most)
        textures.setTextureSize(size.width, size.height)
        textures.startListening(observer::onFrameCaptured)
        val target = Surface(textures.surfaceTexture).also { surface = it }
        display = recording.createVirtualDisplay(
            "YapYap",
            size.width,
            size.height,
            context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            target,
            null,
            null,
        )
        observer.onCapturerStarted(true)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            displays.registerDisplayListener(turns, textures.handler)
        }
    }

    private fun resize(content: VideoSize) {
        val display = display ?: return
        val size = fitted(content, most)
        textures.setTextureSize(size.width, size.height)
        display.resize(size.width, size.height, context.resources.displayMetrics.densityDpi)
    }

    override fun stopCapture() = onThread {
        displays.unregisterDisplayListener(turns)
        textures.stopListening()
        display?.release()
        display = null
        surface?.release()
        surface = null
        projection?.let {
            it.unregisterCallback(events)
            it.stop()
        }
        projection = null
        observer.onCapturerStopped()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit
    override fun dispose() = Unit
    override fun isScreencast(): Boolean = true

    @Suppress("DEPRECATION") // Its replacement needs a window, and a share goes on without one.
    private fun screenSize(): VideoSize {
        val screen = Point().also { displays.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(it) }
        return VideoSize(screen.x, screen.y)
    }

    private fun onThread(block: () -> Unit) = ThreadUtils.invokeAtFrontUninterruptibly(textures.handler, block)
}

/** The camera's largest format no bigger than [format]'s size; the size itself when it has none, for the nearest one. */
private fun captureFormat(supported: List<CaptureFormat>, format: VideoFormat): VideoSize {
    val size = format.maxSize ?: VideoSize(1280, 720)
    return supported.filter { it.width <= size.width && it.height <= size.height }
        .maxByOrNull { it.width * it.height }
        ?.let { VideoSize(it.width, it.height) }
        ?: size
}

/** [screen] shrunk to fit [most], which is given lying down, whichever way the screen is; even, as encoders want it. */
internal fun fitted(screen: VideoSize, most: VideoSize?): VideoSize {
    val scale = if (most == null) 1.0 else minOf(
        1.0,
        max(most.width, most.height).toDouble() / max(screen.width, screen.height),
        min(most.width, most.height).toDouble() / min(screen.width, screen.height),
    )
    fun even(side: Int) = ((side * scale).toInt() / 2 * 2).coerceAtLeast(2)
    return VideoSize(even(screen.width), even(screen.height))
}

/** Completes [started] with the camera's first frame or its failure; a failure after that [ended] the capture. */
private class CameraEvents(private val ended: () -> Unit) : CameraVideoCapturer.CameraEventsHandler {
    val started = CompletableDeferred<Unit>()
    private val over = AtomicBoolean(false)

    override fun onFirstFrameAvailable() {
        started.complete(Unit)
    }

    override fun onCameraError(errorDescription: String) = failed(errorDescription)

    /** Another app took the camera, or the app left the screen. */
    override fun onCameraDisconnected() = failed("The camera was taken away")

    private fun failed(reason: String) {
        if (started.completeExceptionally(IllegalStateException(reason))) return
        if (over.compareAndSet(false, true)) ended()
    }

    override fun onCameraFreezed(errorDescription: String) = Unit
    override fun onCameraOpening(cameraName: String) = Unit
    override fun onCameraClosed() = Unit
}

/**
 * Turns a camera's frames upright before they are sent. A camera hands them out as its sensor lies, with the turn they
 * need noted beside them, and a receiver may show them without it, as the desktop does.
 */
private class UprightFrames(private val next: CapturerObserver) : CapturerObserver by next {
    override fun onFrameCaptured(frame: NativeFrame) {
        val texture = frame.buffer as? TextureBufferImpl
        if (frame.rotation == 0 || texture == null) {
            next.onFrameCaptured(frame)
            return
        }
        val turn = Matrix().apply { setRotate(frame.rotation.toFloat(), 0.5f, 0.5f) }
        val upright = NativeFrame(
            texture.applyTransformMatrix(turn, frame.rotatedWidth, frame.rotatedHeight),
            0,
            frame.timestampNs,
        )
        next.onFrameCaptured(upright)
        upright.release()
    }
}

/** A frame valid while libwebrtc's sink callback runs; converted only when asked. */
internal class AndroidVideoFrame(private val frame: NativeFrame) : VideoFrame {
    override val width: Int get() = frame.rotatedWidth
    override val height: Int get() = frame.rotatedHeight

    override fun writeBgra(into: ByteArray) {
        val picture = checkNotNull(frame.buffer.toI420()) { "The frame could not be read" }
        val upright = if (frame.rotation == 0) picture else try {
            turned(picture, frame.rotation)
        } finally {
            picture.release()
        }
        try {
            i420ToBgra(upright, into)
        } finally {
            upright.release()
        }
    }

    private fun turned(from: NativeFrame.I420Buffer, degrees: Int): NativeFrame.I420Buffer {
        val to = JavaI420Buffer.allocate(width, height)
        YuvHelper.I420Rotate(
            from.dataY, from.strideY, from.dataU, from.strideU, from.dataV, from.strideV,
            to.dataY, to.strideY, to.dataU, to.strideU, to.dataV, to.strideV,
            from.width, from.height, degrees,
        )
        return to
    }
}

/** BT.601 at video range, as cameras and screens are encoded, in 8-bit fixed point; the library has no conversion for it. */
private fun i420ToBgra(from: NativeFrame.I420Buffer, into: ByteArray) {
    val width = from.width
    val chroma = (width + 1) / 2
    val y = ByteArray(width)
    val u = ByteArray(chroma)
    val v = ByteArray(chroma)
    fun read(plane: ByteBuffer, start: Int, row: ByteArray) {
        plane.position(start)
        plane.get(row)
    }
    val dataY = from.dataY
    val dataU = from.dataU
    val dataV = from.dataV
    var out = 0
    for (line in 0 until from.height) {
        read(dataY, line * from.strideY, y)
        if (line % 2 == 0) {
            read(dataU, line / 2 * from.strideU, u)
            read(dataV, line / 2 * from.strideV, v)
        }
        for (x in 0 until width) {
            val light = 298 * ((y[x].toInt() and 0xFF) - 16) + 128
            val blue = (u[x shr 1].toInt() and 0xFF) - 128
            val red = (v[x shr 1].toInt() and 0xFF) - 128
            into[out] = ((light + 516 * blue) shr 8).coerceIn(0, 255).toByte()
            into[out + 1] = ((light - 100 * blue - 208 * red) shr 8).coerceIn(0, 255).toByte()
            into[out + 2] = ((light + 409 * red) shr 8).coerceIn(0, 255).toByte()
            into[out + 3] = -1
            out += 4
        }
    }
}
