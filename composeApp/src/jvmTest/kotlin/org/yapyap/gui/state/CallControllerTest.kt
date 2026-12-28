@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.CodecChoice
import org.yapyap.gui.prefs.InputMode
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.gui.prefs.StreamFrameRate
import org.yapyap.gui.prefs.StreamPriority
import org.yapyap.gui.prefs.StreamQuality
import org.yapyap.gui.prefs.StreamResolution
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.prefs.ViewerData
import org.yapyap.gui.prefs.ViewerFrameRate
import org.yapyap.gui.prefs.ViewerLimit
import org.yapyap.gui.prefs.ViewerSize
import org.yapyap.gui.prefs.VoiceDetection
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.prefs.loudnessLevel
import org.yapyap.gui.prefs.loudnessPosition
import org.yapyap.media.AudioApp
import org.yapyap.media.AudioAppId
import org.yapyap.media.AudioOptions
import org.yapyap.media.Bitrate
import org.yapyap.media.CameraFacing
import org.yapyap.media.DesktopAudio
import org.yapyap.media.Media
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.MediaDeviceKind
import org.yapyap.media.MicTest
import org.yapyap.media.OpenResult
import org.yapyap.media.StreamLimit
import org.yapyap.media.VideoCodec
import org.yapyap.media.VideoContent
import org.yapyap.media.VideoFormat
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSettings
import org.yapyap.media.VideoSize
import org.yapyap.media.VideoSubscription
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.AudioLevels
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CallPeer
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.PublishRefusal
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.PeerConnectionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val UNUSED = "not used by CallController.start"
private val FRONT = MediaDeviceId("camera:front")
private val BACK = MediaDeviceId("camera:back")

class CallControllerTest {
    private val roomId = RoomId(Uuid.random())
    private val alice = AccountId("a")
    private val alicePeer = PeerId("p")
    private val errors = mutableListOf<String>()

    private class RecordingCallService : CallService {
        override val calls = MutableStateFlow<Map<RoomId, RoomCall>>(emptyMap())
        override val current = MutableStateFlow<CurrentCall?>(null)
        override val audioLevels = MutableStateFlow(AudioLevels.NONE)
        override val ringing = MutableStateFlow<Set<RoomId>>(emptySet())

        val inputs = mutableListOf<Pair<MediaDeviceId?, AudioOptions>>()
        val gates = mutableListOf<VoiceGate>()
        val transmitting = mutableListOf<Boolean>()
        val userMuted = mutableListOf<Pair<AccountId, Boolean>>()
        val userVolume = mutableListOf<Triple<AccountId, PeerId?, Double>>()
        val streamVolume = mutableListOf<Pair<AccountId, Double>>()

        val joins = mutableListOf<RoomId>()

        override suspend fun join(roomId: RoomId): Outcome<JoinRefusal> {
            joins += roomId
            return Outcome.Published
        }

        override suspend fun leave() = error(UNUSED)
        override suspend fun decline(roomId: RoomId) = error(UNUSED)
        override suspend fun setMuted(muted: Boolean) = error(UNUSED)
        override suspend fun setDeafened(deafened: Boolean) = error(UNUSED)

        /** Every publish (kind to source) and unpublish (kind to null), in order. */
        val publishes = mutableListOf<Pair<SourceKind, LocalSourceId?>>()

        /** Every watch change as (account, kind, on), in order. */
        val watches = mutableListOf<Triple<AccountId, SourceKind, Boolean>>()

        override suspend fun publish(kind: SourceKind, source: LocalSourceId): Outcome<PublishRefusal> {
            publishes += kind to source
            return Outcome.Published
        }

        override suspend fun unpublish(kind: SourceKind) {
            publishes += kind to null
        }

        override suspend fun watch(account: AccountId, kind: SourceKind) {
            watches += Triple(account, kind, true)
        }

        override suspend fun stopWatching(account: AccountId, kind: SourceKind) {
            watches += Triple(account, kind, false)
        }

        override suspend fun setTransmitting(on: Boolean) {
            transmitting += on
        }

        override suspend fun setUserMuted(account: AccountId, muted: Boolean, device: PeerId?) {
            userMuted += account to muted
        }

        override suspend fun setInput(device: MediaDeviceId?, audio: AudioOptions, gate: VoiceGate) {
            inputs += device to audio
            gates += gate
        }

        override suspend fun setUserVolume(account: AccountId, volume: Double, device: PeerId?) {
            userVolume += Triple(account, device, volume)
        }

        override suspend fun setStreamVolume(account: AccountId, volume: Double) {
            streamVolume += account to volume
        }

        /** Every stream limit handed to the core, in order. */
        val streamLimits = mutableListOf<Pair<AccountId, StreamLimit?>>()

        override suspend fun setStreamLimit(account: AccountId, limit: StreamLimit?) {
            streamLimits += account to limit
        }
    }

    private class RecordingMedia : Media {
        override fun setDialingTone(on: Boolean) = Unit

        override val devices = MutableStateFlow<List<MediaDevice>>(emptyList())
        override val stalled = MutableStateFlow(false)
        val playoutDevices = mutableListOf<MediaDeviceId?>()

        /** Every source closed, in order. */
        val closed = mutableListOf<LocalSourceId>()

        /** What [open] answers, for the screen being shared or the camera turned on. */
        var screenResult: OpenResult = OpenResult.Failed

        /** Every device opened, in order. */
        val openedDevices = mutableListOf<MediaDeviceId>()

        /** Every format a device was opened at, in order. */
        val openedFormats = mutableListOf<VideoFormat>()

        /** The codecs the GPU encodes; set it to test the share dialog's warning. */
        var hardwareCodecs: Set<VideoCodec> = emptySet()

        /** Every video setting handed to the core, in order. */
        val videoSettings = mutableListOf<VideoSettings>()

        /** What [openDesktopAudio] answers. */
        var soundResult: OpenResult = OpenResult.Failed

        /** Every desktop sound asked for, in order. */
        val desktopTargets = mutableListOf<DesktopAudio>()

        override suspend fun micTest(audio: AudioOptions, gate: VoiceGate): MicTest? = null

        override suspend fun listScreens(): List<MediaDevice> = emptyList()

        override suspend fun listAudioApps(): List<AudioApp> = emptyList()

        /** What every device was opened for, in order. */
        val openedContents = mutableListOf<VideoContent>()

        override suspend fun open(device: MediaDeviceId, format: VideoFormat, content: VideoContent): OpenResult {
            openedDevices += device
            openedFormats += format
            openedContents += content
            return screenResult
        }

        override fun hardwareVideoCodecs(): Set<VideoCodec> = hardwareCodecs

        override fun setVideoSettings(settings: VideoSettings) {
            videoSettings += settings
        }

        override suspend fun openDesktopAudio(target: DesktopAudio): OpenResult {
            desktopTargets += target
            return soundResult
        }

        override fun showVideo(source: LocalSourceId, frames: (VideoFrame) -> Unit): VideoSubscription? = null

        override fun showVideo(stream: RemoteStreamId, frames: (VideoFrame) -> Unit): VideoSubscription? = null

        override fun close(source: LocalSourceId) {
            closed += source
        }

        override suspend fun setPlayoutDevice(device: MediaDeviceId?) {
            playoutDevices += device
        }
    }

    private fun TestScope.newPrefs(): UiPreferencesController = UiPreferencesController(
        scope = backgroundScope,
        readFile = { null },
        writeFile = {},
        onWriteError = {},
    )

    private fun TestScope.newController(
        service: RecordingCallService,
        media: RecordingMedia,
        prefs: UiPreferencesController,
        microphoneAllowed: Boolean = true,
        cameraAllowed: Boolean = true,
        voiceDetector: Boolean = true,
        desktopAudio: Boolean = true,
    ): CallController = CallController(
        scope = backgroundScope,
        calls = service,
        media = media,
        prefs = prefs,
        clock = { testScheduler.currentTime.milliseconds },
        askPermissions = { microphoneAllowed },
        askCamera = { cameraAllowed },
        voiceDetector = voiceDetector,
        desktopAudio = desktopAudio,
        onError = { errors += it },
    )

    private fun TestScope.startController(controller: CallController) {
        backgroundScope.launch { controller.start() }
        runCurrent()
    }

    private fun UiPreferencesController.updateVoice(change: VoicePrefs.() -> VoicePrefs) =
        update { it.copy(voice = it.voice.change()) }

    private fun call(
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

    @Test
    fun mediaStalled_coreReportsStall_toastsOnce() = runTest {
        val media = RecordingMedia()
        val controller = newController(RecordingCallService(), media, newPrefs())
        startController(controller)
        assertTrue(errors.isEmpty())

        media.stalled.value = true
        runCurrent()

        assertTrue(controller.mediaStalled.value)
        assertEquals(1, errors.size)
    }

    @Test
    fun start_microphoneLostInACall_saysSoOnce() = runTest {
        val service = RecordingCallService()
        startController(newController(service, RecordingMedia(), newPrefs()))
        service.current.value = call()
        runCurrent()
        assertTrue(errors.isEmpty())

        service.current.value = call(microphone = false)
        runCurrent()
        service.current.value = call(microphone = false, muted = true)
        runCurrent()

        assertEquals(1, errors.size)
    }

    @Test
    fun start_joinedWithoutAMicrophone_isNoLoss() = runTest {
        val service = RecordingCallService()
        startController(newController(service, RecordingMedia(), newPrefs()))

        service.current.value = call(microphone = false)
        runCurrent()

        assertTrue(errors.isEmpty())
    }

    @Test
    fun start_savedSettings_appliedToCore() = runTest {
        val service = RecordingCallService()
        val media = RecordingMedia()
        val prefs = newPrefs()
        prefs.updateVoice {
            copy(inputDevice = "mic-1", outputDevice = "spk-1", echoCancellation = false)
        }
        startController(newController(service, media, prefs))

        assertEquals(
            listOf<Pair<MediaDeviceId?, AudioOptions>>(MediaDeviceId("mic-1") to AudioOptions(echoCancellation = false)),
            service.inputs
        )
        assertEquals(listOf<MediaDeviceId?>(MediaDeviceId("spk-1")), media.playoutDevices)
        assertEquals(listOf(true), service.transmitting)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun outputDeviceChange_reappliesOutputOnly() = runTest {
        val service = RecordingCallService()
        val media = RecordingMedia()
        val prefs = newPrefs()
        prefs.updateVoice { copy(outputDevice = "spk-1") }
        startController(newController(service, media, prefs))

        prefs.updateVoice { copy(outputDevice = "spk-2") }
        runCurrent()

        assertEquals(listOf<MediaDeviceId?>(MediaDeviceId("spk-1"), MediaDeviceId("spk-2")), media.playoutDevices)
        assertEquals(1, service.inputs.size)
    }

    @Test
    fun setOutputDevice_chosenThenAutomatic_savedAndApplied() = runTest {
        val media = RecordingMedia()
        val prefs = newPrefs()
        val controller = newController(RecordingCallService(), media, prefs)
        startController(controller)

        controller.setOutputDevice(MediaDeviceId("speaker:loudspeaker"))
        runCurrent()
        controller.setOutputDevice(null)
        runCurrent()

        assertNull(prefs.prefs.value.voice.outputDevice)
        assertEquals(listOf(null, MediaDeviceId("speaker:loudspeaker"), null), media.playoutDevices)
    }

    @Test
    fun setInputDevice_chosenThenAutomatic_savedAndApplied() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setInputDevice(MediaDeviceId("mic:phone"))
        runCurrent()
        controller.setInputDevice(null)
        runCurrent()

        assertNull(prefs.prefs.value.voice.inputDevice)
        assertEquals(listOf(null, MediaDeviceId("mic:phone"), null), service.inputs.map { it.first })
    }

    @Test
    fun toggleCamera_notAllowed_saysSoAndOpensNothing() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()

        newController(service, media, newPrefs(), cameraAllowed = false).toggleCamera()
        runCurrent()

        assertEquals(1, errors.size)
        assertTrue(media.openedDevices.isEmpty())
        assertTrue(service.publishes.isEmpty())
    }

    @Test
    fun switchCamera_cameraOn_closesItBeforeOpeningTheOther() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()
        val controller = newController(service, media, newPrefs())
        controller.toggleCamera()
        runCurrent()
        assertEquals(CameraFacing.FRONT, controller.camera.value?.device?.facing)
        service.current.value = call(published = mapOf(SourceKind.CAMERA to camera))

        controller.switchCamera()
        runCurrent()

        assertEquals(listOf(FRONT, BACK), media.openedDevices)
        assertEquals(CameraFacing.BACK, controller.camera.value?.device?.facing)
        assertEquals(
            listOf<Pair<SourceKind, LocalSourceId?>>(
                SourceKind.CAMERA to camera,
                SourceKind.CAMERA to null,
                SourceKind.CAMERA to camera,
            ),
            service.publishes,
        )
        assertTrue(errors.isEmpty())
    }

    @Test
    fun toggleCamera_phoneWithOneCamera_offersNoOther() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()
        media.devices.value = media.devices.value.filter { it.id == FRONT }
        val controller = newController(service, media, newPrefs())

        controller.toggleCamera()
        runCurrent()

        assertEquals(FRONT, controller.camera.value?.device?.id)
        assertNull(controller.camera.value?.other)
    }

    @Test
    fun switchCamera_cameraOff_doesNothing() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()
        val controller = newController(service, media, newPrefs())
        controller.toggleCamera()
        runCurrent()

        controller.switchCamera()
        runCurrent()

        assertEquals(listOf(FRONT), media.openedDevices)
    }

    private val camera = LocalSourceId(Uuid.random())

    private fun phoneCameras() = RecordingMedia().apply {
        devices.value = listOf(
            MediaDevice(FRONT, MediaDeviceKind.CAMERA, label = "", facing = CameraFacing.FRONT),
            MediaDevice(BACK, MediaDeviceKind.CAMERA, label = "", facing = CameraFacing.BACK),
        )
        screenResult = OpenResult.Opened(camera)
    }

    @Test
    fun join_permissionsGranted_joinsWithoutToast() = runTest {
        val service = RecordingCallService()
        val controller = newController(service, RecordingMedia(), newPrefs())

        controller.join(roomId)
        runCurrent()

        assertEquals(listOf(roomId), service.joins)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun join_microphoneRefused_toastsAndJoinsListeningOnly() = runTest {
        val service = RecordingCallService()
        val controller = newController(service, RecordingMedia(), newPrefs(), microphoneAllowed = false)

        controller.join(roomId)
        runCurrent()

        assertEquals(listOf(roomId), service.joins)
        assertEquals(1, errors.size)
    }

    @Test
    fun voiceGate_default_isTheVoiceDetectorAlone() {
        assertEquals(VoiceGate.VoiceActivity(voice = true, loudness = null), VoicePrefs().voiceGate())
    }

    @Test
    fun voiceGate_loudness_mapsThePositionOnTheDecibelScale() {
        val voice = VoicePrefs(voiceDetection = VoiceDetection.LOUDNESS, loudnessThreshold = 0.5)

        val gate = assertIs<VoiceGate.VoiceActivity>(voice.voiceGate())
        assertFalse(gate.voice)
        assertEquals(0.0316, assertNotNull(gate.loudness), 0.0001)
    }

    @Test
    fun voiceGate_bothAtTheLeftEnd_isTheVoiceDetectorAlone() {
        val voice = VoicePrefs(voiceDetection = VoiceDetection.BOTH, loudnessThreshold = 0.0)

        assertEquals(VoiceGate.VoiceActivity(voice = true, loudness = 0.0), voice.voiceGate())
    }

    @Test
    fun loudnessPosition_ofLoudnessLevel_isThePosition() {
        listOf(0.1, 0.5, 0.9, 1.0).forEach { position ->
            assertEquals(position, loudnessPosition(loudnessLevel(position)), 1e-9)
        }
        assertEquals(0.0, loudnessPosition(0.0))
    }

    @Test
    fun voiceGate_pushToTalkWithoutKey_isVoiceActivity() {
        val voice = VoicePrefs(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = null)

        assertEquals(VoiceGate.VoiceActivity(), voice.voiceGate())
    }

    @Test
    fun start_savedInputMode_handsGateToCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        prefs.updateVoice { copy(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = 42L) }
        startController(newController(service, RecordingMedia(), prefs))

        assertEquals(listOf<VoiceGate>(VoiceGate.PushToTalk), service.gates)
    }

    @Test
    fun pushToTalkOn_withKey_transmitsOnlyWhileHeld() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        prefs.updateVoice { copy(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = 42L) }
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        assertTrue(controller.pushToTalk.value)
        assertEquals(listOf(false), service.transmitting)

        controller.setPushToTalkHeld(true)
        runCurrent()
        assertEquals(listOf(false, true), service.transmitting)

        controller.setPushToTalkHeld(false)
        runCurrent()
        assertEquals(listOf(false, true, false), service.transmitting)
    }

    @Test
    fun pushToTalkOn_withoutKey_transmitsAndIgnoresHeld() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        prefs.updateVoice { copy(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = null) }
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        assertFalse(controller.pushToTalk.value)
        controller.setPushToTalkHeld(false)
        runCurrent()
        assertEquals(listOf(true), service.transmitting)
    }

    @Test
    fun toggleUserMuted_firstCall_mutesAndSaves() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.toggleUserMuted(alice)
        runCurrent()

        assertEquals(listOf(alice.id), prefs.prefs.value.voice.mutedUsers)
        assertEquals(listOf(alice to true), service.userMuted)
    }

    @Test
    fun toggleUserMuted_secondCall_unmutesAndRemoves() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.toggleUserMuted(alice)
        runCurrent()
        controller.toggleUserMuted(alice)
        runCurrent()

        assertEquals(emptyList(), prefs.prefs.value.voice.mutedUsers)
        assertEquals(listOf(alice to true, alice to false), service.userMuted)
    }

    @Test
    fun userVolume_savedAtStart_handedToCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        prefs.updateVoice { copy(userVolumes = mapOf(alice.id to 1.5)) }
        startController(newController(service, RecordingMedia(), prefs))

        assertEquals(listOf<Triple<AccountId, PeerId?, Double>>(Triple(alice, null, 1.5)), service.userVolume)
    }

    @Test
    fun setUserVolume_halfVolume_savesAndReachesCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setUserVolume(alice, 0.5)
        runCurrent()

        assertEquals(mapOf(alice.id to 0.5), prefs.prefs.value.voice.userVolumes)
        assertEquals(listOf<Triple<AccountId, PeerId?, Double>>(Triple(alice, null, 0.5)), service.userVolume)
    }

    @Test
    fun setUserVolume_back_toDefault_removesEntryAndHandsOneToCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setUserVolume(alice, 1.5)
        runCurrent()
        controller.setUserVolume(alice, 1.0)
        runCurrent()

        assertEquals(emptyMap(), prefs.prefs.value.voice.userVolumes)
        assertEquals(
            listOf<Triple<AccountId, PeerId?, Double>>(Triple(alice, null, 1.5), Triple(alice, null, 1.0)),
            service.userVolume,
        )
    }

    @Test
    fun setStreamVolume_halfVolume_savesAndReachesCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setStreamVolume(alice, 0.5)
        runCurrent()

        assertEquals(mapOf(alice.id to 0.5), prefs.prefs.value.voice.streamVolumes)
        assertEquals(listOf(alice to 0.5), service.streamVolume)
    }

    @Test
    fun setStreamVolume_back_toDefault_removesEntryAndHandsOneToCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setStreamVolume(alice, 0.5)
        runCurrent()
        controller.setStreamVolume(alice, 1.0)
        runCurrent()

        assertEquals(emptyMap(), prefs.prefs.value.voice.streamVolumes)
        assertEquals(listOf(alice to 0.5, alice to 1.0), service.streamVolume)
    }

    @Test
    fun setStreamLimit_setThenLifted_savedAndHandedToCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)
        val limit = ViewerLimit(ViewerSize.P480, ViewerFrameRate.FPS_5, ViewerData.KBPS_100)

        controller.setStreamLimit(alice, limit)
        runCurrent()
        assertEquals(mapOf(alice.id to limit), prefs.prefs.value.voice.streamLimits)
        controller.setStreamLimit(alice, ViewerLimit.NONE)
        runCurrent()

        assertEquals(emptyMap(), prefs.prefs.value.voice.streamLimits)
        assertEquals(
            listOf(alice to StreamLimit(VideoSize(854, 480), 5, Bitrate(100_000)), alice to null),
            service.streamLimits,
        )
    }

    @Test
    fun start_savedStreamLimit_handedToCore() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamLimits = mapOf(alice.id to ViewerLimit(frameRate = ViewerFrameRate.FPS_10))) }

        startController(newController(service, RecordingMedia(), prefs))

        assertEquals(listOf<Pair<AccountId, StreamLimit?>>(alice to StreamLimit(maxFrameRate = 10)), service.streamLimits)
    }

    @Test
    fun setUserVolume_aboveTwo_coercedToTwo() = runTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setUserVolume(alice, 3.0)
        runCurrent()

        assertEquals(mapOf(alice.id to 2.0), prefs.prefs.value.voice.userVolumes)
        assertEquals(listOf<Triple<AccountId, PeerId?, Double>>(Triple(alice, null, 2.0)), service.userVolume)
    }

    @Test
    fun speaking_peerLevelAboveThreshold_accountSpeaks() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0f, selfSpeaking = false, peers = mapOf(alicePeer to 0.5f))
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(setOf(alice), controller.speaking.value.accounts)
    }

    @Test
    fun speaking_peerLevelsDropToZero_accountStopsAfterHold() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0f, selfSpeaking = false, peers = mapOf(alicePeer to 0.5f))
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        service.audioLevels.value = AudioLevels(self = 0f, selfSpeaking = false, peers = mapOf(alicePeer to 0f))
        runCurrent()
        assertEquals(setOf(alice), controller.speaking.value.accounts)

        advanceTimeBy(SPEAKING_HOLD)
        runCurrent()
        assertEquals(Speaking.NONE, controller.speaking.value)
    }

    @Test
    fun speaking_unmutedLoudSelf_selfSpeaks() = runTest {
        val service = RecordingCallService()
        service.current.value = call(muted = false, transmitting = true)
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = true, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(Speaking(self = true, accounts = emptySet()), controller.speaking.value)
    }

    @Test
    fun speaking_selfRing_followsSelfSpeaking() = runTest {
        val service = RecordingCallService()
        service.current.value = call(muted = false, transmitting = true)
        service.audioLevels.value = AudioLevels(self = 0.001f, selfSpeaking = true, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)
        assertEquals(true, controller.speaking.value.self)

        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = false, peers = emptyMap())
        runCurrent()
        assertEquals(false, controller.speaking.value.self)
    }

    @Test
    fun speaking_selfMuted_selfNotSpeaking() = runTest {
        val service = RecordingCallService()
        service.current.value = call(muted = true, transmitting = true)
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = false, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(Speaking(self = false, accounts = emptySet()), controller.speaking.value)
    }

    @Test
    fun speaking_noVoiceDetector_quietSelf_doesNotRing() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0.001f, selfSpeaking = false, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs(), voiceDetector = false)
        startController(controller)

        assertFalse(controller.speaking.value.self)
    }

    @Test
    fun speaking_noVoiceDetector_loudSelf_ringsForTheHold() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = false, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs(), voiceDetector = false)
        startController(controller)
        assertTrue(controller.speaking.value.self)

        service.audioLevels.value = AudioLevels(self = 0.001f, selfSpeaking = false, peers = emptyMap())
        runCurrent()
        assertTrue(controller.speaking.value.self)
        advanceTimeBy(SPEAKING_HOLD)
        runCurrent()
        assertFalse(controller.speaking.value.self)
    }

    @Test
    fun speaking_withVoiceDetector_selfRingFollowsSelfSpeaking() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = false, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs(), voiceDetector = true)
        startController(controller)
        assertFalse(controller.speaking.value.self)

        service.audioLevels.value = AudioLevels(self = 0.001f, selfSpeaking = true, peers = emptyMap())
        runCurrent()
        assertTrue(controller.speaking.value.self)
    }

    @Test
    fun speaking_noCurrentCall_isNone() = runTest {
        val service = RecordingCallService()
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = true, peers = mapOf(alicePeer to 0.5f))
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(Speaking.NONE, controller.speaking.value)
    }

    @Test
    fun showCameras_shownAccount_watchedOnce_andHiddenOneStopped() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.showCameras(setOf(alice))
        runCurrent()
        service.current.value =
            call().let { it.copy(self = it.self.copy(watching = mapOf(alice to setOf(SourceKind.CAMERA)))) }
        runCurrent()
        controller.showCameras(emptySet())
        runCurrent()

        assertEquals(
            listOf(Triple(alice, SourceKind.CAMERA, true), Triple(alice, SourceKind.CAMERA, false)),
            service.watches,
        )
    }

    @Test
    fun setOnScreen_appLeavesTheScreen_camerasStopUntilItReturns() = runTest {
        val service = RecordingCallService()
        service.current.value = call(watching = mapOf(alice to setOf(SourceKind.CAMERA)))
        val controller = newController(service, RecordingMedia(), newPrefs())
        controller.showCameras(setOf(alice))
        startController(controller)

        controller.setOnScreen(false)
        runCurrent()
        service.current.value = call()
        runCurrent()
        controller.setOnScreen(true)
        runCurrent()

        assertEquals(
            listOf(Triple(alice, SourceKind.CAMERA, false), Triple(alice, SourceKind.CAMERA, true)),
            service.watches,
        )
    }

    @Test
    fun stopWatchingStreams_poppedOutScreen_isKept() = runTest {
        val bob = AccountId("b")
        val service = RecordingCallService()
        service.current.value =
            call(watching = mapOf(alice to setOf(SourceKind.SCREEN, SourceKind.CAMERA), bob to setOf(SourceKind.SCREEN)))
        val controller = newController(service, RecordingMedia(), newPrefs())
        controller.popOut(CallVideoKey(bob, SourceKind.SCREEN))

        controller.stopWatchingStreams()
        runCurrent()

        assertEquals(listOf(Triple(alice, SourceKind.SCREEN, false)), service.watches)
    }

    @Test
    fun talker_shortRemark_keepsWhoSpokeBefore() = runTest {
        val bob = AccountId("b")
        val bobPeer = PeerId("q")
        val service = RecordingCallService()
        service.current.value = call().let {
            it.copy(peers = it.peers + CallPeer(bob, bobPeer, PeerConnectionState.CONNECTED, emptyMap()))
        }
        service.calls.value = mapOf(
            roomId to RoomCall(
                roomId,
                listOf(alice, bob).map {
                    CallParticipant(
                        it, Instant.fromEpochSeconds(1), muted = false, deafened = false, camera = true,
                        streaming = false, watchers = emptyMap(),
                    )
                },
                since = Instant.fromEpochSeconds(1),
            ),
        )
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)
        fun loud(vararg peers: PeerId) {
            service.audioLevels.value =
                AudioLevels(self = 0f, selfSpeaking = false, peers = peers.associateWith { 0.5f })
        }

        loud(alicePeer)
        advanceTimeBy(400.milliseconds)
        assertNull(controller.talker.value)
        repeat(8) {
            loud(alicePeer)
            service.audioLevels.value = service.audioLevels.value.copy(self = it / 1000f)
            advanceTimeBy(300.milliseconds)
        }
        assertEquals(alice, controller.talker.value)

        loud(bobPeer)
        advanceTimeBy(300.milliseconds)
        service.audioLevels.value = AudioLevels.NONE
        advanceTimeBy(5000.milliseconds)
        assertEquals(alice, controller.talker.value)
    }

    @Test
    fun shareScreen_streamSoundAllButYapYap_publishesScreenThenDesktopSound() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        val sound = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        media.soundResult = OpenResult.Opened(sound)
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"))
        runCurrent()

        assertEquals(listOf<DesktopAudio>(DesktopAudio.AllButOurs), media.desktopTargets)
        assertEquals(
            listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen, SourceKind.SCREEN_AUDIO to sound),
            service.publishes,
        )
        assertTrue(errors.isEmpty())
    }

    @Test
    fun shareScreen_desktopAudioUnavailable_sharesScreenWithoutSoundOrError() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        newController(service, media, prefs, desktopAudio = false).shareScreen(MediaDeviceId("screen-1"))
        runCurrent()

        assertTrue(media.desktopTargets.isEmpty())
        assertEquals(listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen), service.publishes)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun start_savedVideoPrefs_handsVideoSettingsToMedia() = runTest {
        val media = RecordingMedia()
        val prefs = newPrefs()
        prefs.updateVoice { copy(screenCodec = CodecChoice.AV1, uploadBudgetMbps = 4) }
        startController(newController(RecordingCallService(), media, prefs))

        assertEquals(
            listOf(VideoSettings(screenCodec = VideoCodec.AV1, uploadBudget = Bitrate(4_000_000))),
            media.videoSettings,
        )
        assertTrue(errors.isEmpty())
    }

    @Test
    fun shareScreen_noQualityGiven_opensSavedStreamFormat() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Cancelled
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamResolution = StreamResolution.P720, streamFrameRate = StreamFrameRate.FPS_15) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"))
        runCurrent()

        assertEquals(listOf(VideoFormat(VideoSize(1280, 720), 15)), media.openedFormats)
        assertEquals(listOf(VideoContent.DETAIL), media.openedContents)
    }

    @Test
    fun shareScreen_qualityGiven_opensItAndSavesItAsDefault() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Cancelled
        val prefs = newPrefs()
        val quality = StreamQuality(StreamResolution.SOURCE, StreamFrameRate.FPS_60, StreamPriority.MOTION)
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), quality = quality)
        runCurrent()

        assertEquals(listOf(VideoFormat(null, 60)), media.openedFormats)
        assertEquals(StreamResolution.SOURCE, prefs.prefs.value.voice.streamResolution)
        assertEquals(StreamFrameRate.FPS_60, prefs.prefs.value.voice.streamFrameRate)
        assertEquals(listOf(VideoContent.MOTION), media.openedContents)
        assertEquals(StreamPriority.MOTION, prefs.prefs.value.voice.streamPriority)
    }

    @Test
    fun shareScreen_pickerDismissed_publishesNothingAndSaysNothing() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Cancelled
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"))
        runCurrent()

        assertTrue(service.publishes.isEmpty())
        assertEquals(emptyList(), media.desktopTargets)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun shareScreen_streamSoundOff_opensNoDesktopSound() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.OFF) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), AudioAppId("app-1"))
        runCurrent()

        assertEquals(emptyList(), media.desktopTargets)
        assertEquals(listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen), service.publishes)
    }

    @Test
    fun shareScreen_streamSoundOneApp_opensChosenApp() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        val sound = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        media.soundResult = OpenResult.Opened(sound)
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.ONE_APP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), AudioAppId("app-1"))
        runCurrent()

        assertEquals(listOf<DesktopAudio>(DesktopAudio.App(AudioAppId("app-1"))), media.desktopTargets)
        assertEquals(
            listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen, SourceKind.SCREEN_AUDIO to sound),
            service.publishes,
        )
    }

    @Test
    fun shareScreen_streamSoundOneAppWithoutApp_opensNoDesktopSound() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Opened(LocalSourceId(Uuid.random()))
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.ONE_APP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), null)
        runCurrent()

        assertEquals(emptyList(), media.desktopTargets)
        assertEquals(1, service.publishes.size)
    }

    @Test
    fun shareScreen_desktopSoundFailed_keepsScreenAndReportsError() = runTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        media.soundResult = OpenResult.Failed
        val prefs = newPrefs()
        prefs.updateVoice { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"))
        runCurrent()

        assertEquals(listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen), service.publishes)
        assertEquals(emptyList(), media.closed)
        assertEquals(1, errors.size)
    }

    private val aliceScreen = CallVideoKey(alice, SourceKind.SCREEN)
    private val aliceCamera = CallVideoKey(alice, SourceKind.CAMERA)

    /** The room's call with alice in it, sending a camera and/or a screen as given. */
    private fun roomWith(camera: Boolean = false, streaming: Boolean = false) = mapOf(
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
    private fun watchingScreen() = call().let { it.copy(self = it.self.copy(watching = mapOf(alice to setOf(SourceKind.SCREEN)))) }

    @Test
    fun toggleFocus_twice_clearsFocus() = runTest {
        val controller = newController(RecordingCallService(), RecordingMedia(), newPrefs())
        startController(controller)

        controller.toggleFocus(aliceScreen)
        assertEquals(aliceScreen, controller.focused.value)

        controller.toggleFocus(aliceScreen)
        assertNull(controller.focused.value)
    }

    @Test
    fun popOut_focusedScreen_clearsFocus() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.toggleFocus(aliceScreen)
        controller.popOut(aliceScreen)

        assertNull(controller.focused.value)
        assertEquals(setOf(aliceScreen), controller.poppedOut.value)
    }

    @Test
    fun popOut_camera_throws() = runTest {
        assertFailsWith<IllegalArgumentException> {
            newController(RecordingCallService(), RecordingMedia(), newPrefs()).popOut(aliceCamera)
        }
    }

    @Test
    fun bringBack_poppedScreen_focusesIt() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen)
        controller.bringBack(aliceScreen)

        assertEquals(emptySet(), controller.poppedOut.value)
        assertEquals(aliceScreen, controller.focused.value)
    }

    @Test
    fun watchStream_nothingFocused_focusesTheScreen() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.watchStream(alice)
        runCurrent()

        assertEquals(aliceScreen, controller.focused.value)
    }

    @Test
    fun watchStream_cameraFocused_keepsTheCamera() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.toggleFocus(aliceCamera)
        controller.watchStream(alice)
        runCurrent()

        assertEquals(aliceCamera, controller.focused.value)
    }

    @Test
    fun stopWatchingStream_poppedOutScreen_dropsItEverywhere() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen)
        controller.toggleFocus(aliceScreen)
        controller.stopWatchingStream(alice)

        assertNull(controller.focused.value)
        assertEquals(emptySet(), controller.poppedOut.value)
    }

    @Test
    fun streamEnds_poppedOutScreen_isDropped() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen)
        runCurrent()
        assertEquals(setOf(aliceScreen), controller.poppedOut.value)

        service.calls.value = roomWith(streaming = false)
        runCurrent()

        assertEquals(emptySet(), controller.poppedOut.value)
    }

    @Test
    fun leave_noCurrentCall_clearsAllViewState() = runTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(camera = true, streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen)
        controller.toggleFocus(aliceCamera)
        runCurrent()
        service.current.value = null
        runCurrent()

        assertNull(controller.focused.value)
        assertEquals(emptySet(), controller.poppedOut.value)
    }

    @Test
    fun videoSettings_codecAndBudget_mapToCoreTypes() {
        val prefs = VoicePrefs(cameraCodec = CodecChoice.VP8, screenCodec = CodecChoice.AUTO, uploadBudgetMbps = 8)

        assertEquals(
            VideoSettings(cameraCodec = VideoCodec.VP8, screenCodec = null, uploadBudget = Bitrate(8_000_000)),
            prefs.videoSettings(),
        )
        assertEquals(VideoSettings(), VoicePrefs().videoSettings())
    }
}
