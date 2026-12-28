@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.media

import WebRTC.RTCAudioSession
import WebRTC.RTCAudioSessionConfiguration
import WebRTC.RTCAudioSessionDelegateProtocol
import kotlinx.cinterop.ExperimentalForeignApi
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetooth
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategorySoloAmbient
import platform.AVFAudio.AVAudioSessionModeVoiceChat
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortBuiltInMic
import platform.AVFAudio.AVAudioSessionPortBuiltInReceiver
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortHeadsetMic
import platform.AVFAudio.AVAudioSessionPortOverrideNone
import platform.AVFAudio.AVAudioSessionPortOverrideSpeaker
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.availableInputs
import platform.AVFAudio.currentRoute
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIDevice
import platform.UIKit.UIUserInterfaceIdiomPhone
import platform.darwin.NSObject
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.Volatile

/**
 * The phone's audio during calls. libwebrtc activates the audio session while it records or plays, with the category set
 * here, and lets go of it after; this routes the sound to the chosen output meanwhile, turns the screen off at the ear,
 * and gives the session its ordinary category back, since other sound would otherwise come out of the earpiece.
 *
 * iOS has no list of outputs: an accessory is found by its microphone or by being in use, and chosen by its microphone.
 *
 * [offCaller] runs a block on another thread than the one it is called on.
 */
internal class IosCallAudio(
    private val offCaller: (() -> Unit) -> Unit = ::onBackgroundQueue,
) : AutoCloseable {
    private val session = RTCAudioSession.sharedInstance()

    /** The output chosen for calls, null for the system's; applied while the session is active. */
    @Volatile
    private var chosen: MediaDeviceId? = null

    internal val delegate: RTCAudioSessionDelegateProtocol = object : NSObject(), RTCAudioSessionDelegateProtocol {
        // libwebrtc calls this holding the session's lock, which a thread may not take twice (it aborts the app), and
        // before it configures the session: the other thread gets the lock once that is done.
        override fun audioSessionDidStartPlayOrRecord(session: RTCAudioSession) = offCaller {
            try {
                route()
            } catch (e: IllegalArgumentException) {
                log("The chosen output is gone", e)
            } catch (e: IllegalStateException) {
                log("The chosen output was refused", e)
            }
            followRoute()
        }

        override fun audioSessionDidStopPlayOrRecord(session: RTCAudioSession) {
            // After libwebrtc let go of the session, which it does behind this call.
            dispatch_async(dispatch_get_main_queue()) {
                if (!session.isActive) {
                    AVAudioSession.sharedInstance().setCategory(AVAudioSessionCategorySoloAmbient, error = null)
                }
            }
            followRoute()
        }
    }

    private val routeObserver = onRouteChange(::followRoute)

    init {
        RTCAudioSessionConfiguration.setWebRTCConfiguration(
            RTCAudioSessionConfiguration.webRTCConfiguration().apply {
                category = checkNotNull(AVAudioSessionCategoryPlayAndRecord)
                categoryOptions = AVAudioSessionCategoryOptionAllowBluetooth
                mode = checkNotNull(AVAudioSessionModeVoiceChat)
            },
        )
        session.addDelegate(delegate)
    }

    /** Plays calls on [device] (null: where iOS routes them), now if a call has sound, else once one does. */
    fun choose(device: MediaDeviceId?) {
        chosen = device
        if (session.isActive) route()
    }

    /** Routes the sound to the [chosen] output, read under the lock so that the newest choice is the one that stays. */
    private fun route() {
        session.lockForConfiguration()
        try {
            val device = chosen
            val port = if (device == LOUDSPEAKER) AVAudioSessionPortOverrideSpeaker else AVAudioSessionPortOverrideNone
            // The setter of the session itself: libwebrtc's proxy takes no missing input.
            val routed = AVAudioSession.sharedInstance().setPreferredInput(inputOf(device), error = null) &&
                    session.overrideOutputAudioPort(port, error = null)
            check(routed) { "iOS refused to route calls to $device" }
        } finally {
            session.unlockForConfiguration()
        }
    }

    /** The microphone that takes the sound to [device], null where iOS or the loudspeaker's override decides. */
    private fun inputOf(device: MediaDeviceId?): AVAudioSessionPortDescription? = when (device) {
        null, LOUDSPEAKER -> null
        EARPIECE -> inputs().firstOrNull { it.portType == AVAudioSessionPortBuiltInMic }
        // Headphones without a microphone are no input; iOS plays on them by itself.
        else -> inputs().firstOrNull { it.toOutput()?.id == device }
            ?: null.also { require(outputs().any { it.id == device }) { "No connected speaker $device" } }
    }

    /** The screen goes dark at the ear only while a call plays on the earpiece. */
    private fun followRoute() {
        val atEar = session.isActive &&
                currentOutputs().any { it.portType == AVAudioSessionPortBuiltInReceiver }
        dispatch_async(dispatch_get_main_queue()) { UIDevice.currentDevice.proximityMonitoringEnabled = atEar }
    }

    override fun close() {
        routeObserver.close()
        session.removeDelegate(delegate)
        dispatch_async(dispatch_get_main_queue()) { UIDevice.currentDevice.proximityMonitoringEnabled = false }
    }

    private fun log(message: String, error: Exception) = AppLog.warn(
        component = LogComponent.MEDIA,
        event = LogEvent.MEDIA_SOURCE_FAILED,
        message = message,
        fields = mapOf("error" to error.message.orEmpty()),
    )

    companion object {
        private val EARPIECE = MediaDeviceId("speaker:earpiece")
        private val LOUDSPEAKER = MediaDeviceId("speaker:loudspeaker")

        /** Runs [changed] whenever the sound's route changes, an accessory coming or going included, until closed. */
        fun onRouteChange(changed: () -> Unit): AutoCloseable {
            val observer = NSNotificationCenter.defaultCenter.addObserverForName(
                AVAudioSessionRouteChangeNotification, `object` = null, queue = null,
            ) { changed() }
            return AutoCloseable { NSNotificationCenter.defaultCenter.removeObserver(observer) }
        }

        /** The outputs a call can use now; without its headset's, wired headphones leave no earpiece to choose. */
        fun outputs(): List<MediaDevice> {
            val accessories = (inputs() + currentOutputs()).mapNotNull { it.toOutput() }.distinctBy { it.id }
            val wired = accessories.any { it.route == AudioRoute.HEADSET }
            val phone = UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPhone
            return listOfNotNull(
                MediaDevice(EARPIECE, MediaDeviceKind.SPEAKER, "", route = AudioRoute.EARPIECE).takeIf { phone && !wired },
                MediaDevice(LOUDSPEAKER, MediaDeviceKind.SPEAKER, "", route = AudioRoute.LOUDSPEAKER),
            ) + accessories
        }

        private fun inputs(): List<AVAudioSessionPortDescription> =
            AVAudioSession.sharedInstance().availableInputs.orEmpty().filterIsInstance<AVAudioSessionPortDescription>()

        private fun currentOutputs(): List<AVAudioSessionPortDescription> =
            AVAudioSession.sharedInstance().currentRoute.outputs.filterIsInstance<AVAudioSessionPortDescription>()

        /** This accessory as an output, by its microphone's port or its speaker's; null for the phone's own. */
        private fun AVAudioSessionPortDescription.toOutput(): MediaDevice? {
            val (route, id) = when (portType) {
                // There is one wired accessory at most.
                AVAudioSessionPortHeadphones, AVAudioSessionPortHeadsetMic, AVAudioSessionPortUSBAudio ->
                    AudioRoute.HEADSET to "speaker:headset"

                // The address, without the profile iOS adds to it.
                AVAudioSessionPortBluetoothHFP, AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothLE ->
                    AudioRoute.BLUETOOTH to "speaker:bluetooth:${UID.substringBeforeLast('-')}"

                else -> return null
            }
            return MediaDevice(MediaDeviceId(id), MediaDeviceKind.SPEAKER, portName, route = route)
        }
    }
}

private fun onBackgroundQueue(block: () -> Unit) =
    dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u), block)
