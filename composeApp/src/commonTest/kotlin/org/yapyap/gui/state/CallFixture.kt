@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.media.CameraFacing
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MediaDeviceKind
import org.yapyap.media.OpenResult
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CallPeer
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.PeerConnectionState

/** Builds [CallController]s over a [RecordingCallService] and a [RecordingMedia], with the call of one room. */
class CallFixture(private val test: TestScope) {
    val scope = test.childScope()
    val roomId = RoomId(Uuid.random())
    val alice = AccountId("a")
    val alicePeer = PeerId("p")
    val errors = ShownTexts()
    val front = MediaDeviceId("camera:front")
    val back = MediaDeviceId("camera:back")

    fun newPrefs(): UiPreferencesController = memoryPrefs(test.backgroundScope)

    fun newController(
        service: RecordingCallService,
        media: RecordingMedia,
        prefs: UiPreferencesController,
        microphoneAllowed: Boolean = true,
        cameraAllowed: Boolean = true,
        voiceDetector: Boolean = true,
        desktopAudio: Boolean = true,
    ): CallController = CallController(
        scope = scope,
        calls = service,
        media = media,
        prefs = prefs,
        clock = { test.testScheduler.currentTime.milliseconds },
        askPermissions = { microphoneAllowed },
        askCamera = { cameraAllowed },
        voiceDetector = voiceDetector,
        desktopAudio = desktopAudio,
        onError = errors,
    )

    fun startController(controller: CallController) {
        test.backgroundScope.launch { controller.start() }
        runCurrent()
    }

    fun runCurrent() = test.runCurrent()

    fun advanceTimeBy(time: Duration) = test.advanceTimeBy(time)

    /** See [TestScope.assertEndsAtOnce]. */
    fun assertEndsAtOnce(action: () -> Unit) = test.assertEndsAtOnce(scope, action)

    fun updateVoice(prefs: UiPreferencesController, change: VoicePrefs.() -> VoicePrefs) =
        prefs.update { it.copy(voice = it.voice.change()) }

    fun call(
        muted: Boolean = false,
        transmitting: Boolean = true,
        published: Map<SourceKind, LocalSourceId> = emptyMap(),
        microphone: Boolean = true,
        watching: Map<AccountId, Set<SourceKind>> = emptyMap(),
    ) = CurrentCall(
        roomId = roomId,
        self = SelfCallState(
            muted = muted,
            deafened = false,
            transmitting = transmitting,
            published = published,
            watching = watching,
            microphone = microphone,
        ),
        peers = listOf(CallPeer(alice, alicePeer, PeerConnectionState.CONNECTED, emptyMap())),
        ringOut = null,
    )

    val camera = LocalSourceId(Uuid.random())

    fun phoneCameras() = RecordingMedia().apply {
        devices.value = listOf(
            MediaDevice(front, MediaDeviceKind.CAMERA, label = "", facing = CameraFacing.FRONT),
            MediaDevice(back, MediaDeviceKind.CAMERA, label = "", facing = CameraFacing.BACK),
        )
        screenResult = OpenResult.Opened(camera)
    }

    val aliceScreen = CallVideoKey(alice, SourceKind.SCREEN)
    val aliceCamera = CallVideoKey(alice, SourceKind.CAMERA)

    /** The room's call with alice in it, sending a camera and/or a screen as given. */
    fun roomWith(camera: Boolean = false, streaming: Boolean = false) = mapOf(
        roomId to RoomCall(
            roomId = roomId,
            participants = listOf(
                CallParticipant(
                    account = alice,
                    joinedAt = Instant.fromEpochMilliseconds(0),
                    muted = false,
                    deafened = false,
                    camera = camera,
                    streaming = streaming,
                    watchers = emptyMap(),
                ),
            ),
            since = Instant.fromEpochMilliseconds(0),
        ),
    )

    /** This device's call, watching alice's screen. */
    fun watchingScreen() =
        call().let { it.copy(self = it.self.copy(watching = mapOf(alice to setOf(SourceKind.SCREEN)))) }
}
