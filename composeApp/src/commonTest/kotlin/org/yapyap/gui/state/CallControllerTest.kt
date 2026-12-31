package org.yapyap.gui.state

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.media.Turn
import org.yapyap.gui.prefs.CodecChoice
import org.yapyap.gui.prefs.InputMode
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.gui.prefs.StreamFrameRate
import org.yapyap.gui.prefs.StreamPriority
import org.yapyap.gui.prefs.StreamQuality
import org.yapyap.gui.prefs.StreamResolution
import org.yapyap.gui.prefs.VoiceData
import org.yapyap.gui.prefs.VoiceDetection
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.prefs.loudnessLevel
import org.yapyap.gui.prefs.loudnessPosition
import org.yapyap.media.AudioAppId
import org.yapyap.media.AudioOptions
import org.yapyap.media.CameraFacing
import org.yapyap.media.DesktopAudio
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.OpenResult
import org.yapyap.media.VideoCodec
import org.yapyap.media.VideoContent
import org.yapyap.media.VideoFormat
import org.yapyap.media.VideoSettings
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.call.AudioLevels
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CallPeer
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.VideoLimit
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

class CallControllerTest {
    private val shareQuality = VoicePrefs().streamQuality()

    private fun callTest(test: suspend CallFixture.() -> Unit) = runTest { CallFixture(this).test() }

    @Test
    fun start_savedSettings_appliedToCore() = callTest {
        val service = RecordingCallService()
        val media = RecordingMedia()
        val prefs = newPrefs()
        updateVoice(prefs) {
            copy(inputDevice = "mic-1", outputDevice = "spk-1", echoCancellation = false)
        }
        startController(newController(service, media, prefs))

        assertEquals(
            listOf<Pair<MediaDeviceId?, AudioOptions>>(MediaDeviceId("mic-1") to AudioOptions(echoCancellation = false)),
            service.inputs
        )
        assertEquals(listOf<MediaDeviceId?>(MediaDeviceId("spk-1")), media.playoutDevices)
        assertEquals(listOf(true), service.transmitting)
        assertTrue(errors.all.isEmpty())
    }

    @Test
    fun outputDeviceChange_reappliesOutputOnly() = callTest {
        val service = RecordingCallService()
        val media = RecordingMedia()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(outputDevice = "spk-1") }
        startController(newController(service, media, prefs))

        updateVoice(prefs) { copy(outputDevice = "spk-2") }
        runCurrent()

        assertEquals(listOf<MediaDeviceId?>(MediaDeviceId("spk-1"), MediaDeviceId("spk-2")), media.playoutDevices)
        assertEquals(1, service.inputs.size)
    }

    @Test
    fun setOutputDevice_theOneAlreadyChosen_appliedAgain() = callTest {
        val media = RecordingMedia()
        val controller = newController(RecordingCallService(), media, newPrefs())
        startController(controller)
        val loudspeaker = MediaDeviceId("speaker:loudspeaker")
        controller.setOutputDevice(loudspeaker)
        runCurrent()

        controller.setOutputDevice(loudspeaker)
        runCurrent()

        assertEquals(listOf(null, loudspeaker, loudspeaker), media.playoutDevices)
    }

    @Test
    fun setOutputDevice_chosenThenAutomatic_savedAndApplied() = callTest {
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
    fun setInputDevice_chosenThenAutomatic_savedAndApplied() = callTest {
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
    fun switchCamera_cameraOn_closesItBeforeOpeningTheOther() = callTest {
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

        assertEquals(listOf(front, back), media.openedDevices)
        assertEquals(CameraFacing.BACK, controller.camera.value?.device?.facing)
        assertEquals(
            listOf<Pair<SourceKind, LocalSourceId?>>(
                SourceKind.CAMERA to camera,
                SourceKind.CAMERA to null,
                SourceKind.CAMERA to camera,
            ),
            service.publishes,
        )
        assertTrue(errors.all.isEmpty())
    }

    @Test
    fun toggleCamera_phoneWithOneCamera_offersNoOther() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()
        media.devices.value = media.devices.value.filter { it.id == front }
        val controller = newController(service, media, newPrefs())

        controller.toggleCamera()
        runCurrent()

        assertEquals(front, controller.camera.value?.device?.id)
        assertNull(controller.camera.value?.other)
    }

    @Test
    fun switchCamera_cameraOff_doesNothing() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()
        val controller = newController(service, media, newPrefs())
        controller.toggleCamera()
        runCurrent()

        controller.switchCamera()
        runCurrent()

        assertEquals(listOf(front), media.openedDevices)
    }

    @Test
    fun join_permissionsGranted_joinsWithoutToast() = callTest {
        val service = RecordingCallService()
        val controller = newController(service, RecordingMedia(), newPrefs())

        val join = controller.join(roomId)
        runCurrent()

        assertTrue(join.isCompleted, "it waits for something: a text")

        assertEquals(listOf(roomId), service.joins)
        assertTrue(errors.all.isEmpty())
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
    fun start_savedInputMode_handsGateToCore() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = 42L) }
        startController(newController(service, RecordingMedia(), prefs))

        assertEquals(listOf<VoiceGate>(VoiceGate.PushToTalk), service.gates)
    }

    @Test
    fun pushToTalkOn_withKey_transmitsOnlyWhileHeld() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = 42L) }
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
    fun pushToTalkOn_withoutKey_transmitsAndIgnoresHeld() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(inputMode = InputMode.PUSH_TO_TALK, pushToTalkKey = null) }
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        assertFalse(controller.pushToTalk.value)
        controller.setPushToTalkHeld(false)
        runCurrent()
        assertEquals(listOf(true), service.transmitting)
    }

    @Test
    fun toggleUserMuted_firstCall_mutesAndSaves() = callTest {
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
    fun toggleUserMuted_secondCall_unmutesAndRemoves() = callTest {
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
    fun userVolume_savedAtStart_handedToCore() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(userVolumes = mapOf(alice.id to 1.5)) }
        startController(newController(service, RecordingMedia(), prefs))

        assertEquals(listOf<Triple<AccountId, PeerId?, Double>>(Triple(alice, null, 1.5)), service.userVolume)
    }

    @Test
    fun setUserVolume_halfVolume_savesAndReachesCore() = callTest {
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
    fun setUserVolume_back_toDefault_removesEntryAndHandsOneToCore() = callTest {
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
    fun setStreamVolume_halfVolume_savesAndReachesCore() = callTest {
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
    fun setStreamVolume_back_toDefault_removesEntryAndHandsOneToCore() = callTest {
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
    fun start_qualityAndDataChanged_coreAsksOthersForThem() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        startController(newController(service, RecordingMedia(), prefs))
        assertEquals(listOf(VideoLimit(MediaSize(1920, 1080), 30)), service.receiveLimits)

        updateVoice(prefs) {
            copy(streamResolution = StreamResolution.P480, streamFrameRate = StreamFrameRate.FPS_5, dataLimitMbps = 0.1)
        }
        runCurrent()
        updateVoice(prefs) {
            copy(streamResolution = StreamResolution.SOURCE, streamFrameRate = StreamFrameRate.SOURCE, dataLimitMbps = null)
        }
        runCurrent()

        assertEquals(
            listOf(VideoLimit(MediaSize(854, 480), 5, Bitrate(100_000)), VideoLimit.NONE),
            service.receiveLimits.drop(1),
        )
    }

    @Test
    fun toggleCamera_qualitySetLower_opensItWithinTheQuality() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamResolution = StreamResolution.P360, streamFrameRate = StreamFrameRate.FPS_10) }

        newController(service, media, prefs).toggleCamera()
        runCurrent()

        assertEquals(listOf(VideoFormat(MediaSize(640, 360), 10)), media.openedFormats)
    }

    @Test
    fun setUserVolume_aboveTheMaximum_comesDownToIt() = callTest {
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
    fun setUserVolume_maximumRaised_goesPastTwo() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        updateVoice(prefs) { withMaxVolume(10.0) }
        val controller = newController(service, RecordingMedia(), prefs)
        startController(controller)

        controller.setUserVolume(alice, 7.0)
        controller.setStreamVolume(alice, 12.0)
        runCurrent()

        assertEquals(listOf<Triple<AccountId, PeerId?, Double>>(Triple(alice, null, 7.0)), service.userVolume)
        assertEquals(listOf(alice to 10.0), service.streamVolume)
    }

    @Test
    fun maxVolume_lowered_bringsLouderVolumesDownInTheCore() = callTest {
        val service = RecordingCallService()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(maxVolume = 10.0, userVolumes = mapOf(alice.id to 7.0), streamVolumes = mapOf(alice.id to 1.5)) }
        startController(newController(service, RecordingMedia(), prefs))

        updateVoice(prefs) { withMaxVolume(3.0) }
        runCurrent()

        assertEquals(listOf(7.0, 3.0), service.userVolume.map { it.third })
        assertEquals(listOf(alice to 1.5), service.streamVolume)
    }

    @Test
    fun inputGain_savedAndChanged_reachesCoreWithoutReopeningTheMicrophone() = callTest {
        val service = RecordingCallService()
        val media = RecordingMedia()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(inputGain = 1.5) }
        startController(newController(service, media, prefs))

        updateVoice(prefs) { copy(inputGain = 3.0) }
        runCurrent()

        assertEquals(listOf(1.5, 3.0), media.inputGains)
        assertEquals(1, service.inputs.size)
    }

    @Test
    fun speaking_peerLevelAboveThreshold_accountSpeaks() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0f, selfSpeaking = false, peers = mapOf(alicePeer to 0.5f))
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(setOf(alice), controller.speaking.value.accounts)
    }

    @Test
    fun speaking_peerLevelsDropToZero_accountStopsAfterHold() = callTest {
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
    fun speaking_unmutedLoudSelf_selfSpeaks() = callTest {
        val service = RecordingCallService()
        service.current.value = call(muted = false, transmitting = true)
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = true, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(Speaking(self = true, accounts = emptySet()), controller.speaking.value)
    }

    @Test
    fun speaking_selfMuted_selfNotSpeaking() = callTest {
        val service = RecordingCallService()
        service.current.value = call(muted = true, transmitting = true)
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = true, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(Speaking(self = false, accounts = emptySet()), controller.speaking.value)
    }

    @Test
    fun speaking_noVoiceDetector_quietSelf_doesNotRing() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0.001f, selfSpeaking = false, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs(), voiceDetector = false)
        startController(controller)

        assertFalse(controller.speaking.value.self)
    }

    @Test
    fun speaking_noVoiceDetector_loudSelf_ringsForTheHold() = callTest {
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
    fun speaking_withVoiceDetector_selfRingFollowsSelfSpeaking() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = false, peers = emptyMap())
        val controller = newController(service, RecordingMedia(), newPrefs(), voiceDetector = true)
        startController(controller)
        assertFalse(controller.speaking.value.self)

        service.audioLevels.value = AudioLevels(self = 0.001f, selfSpeaking = true, peers = emptyMap())
        runCurrent()
        assertTrue(controller.speaking.value.self)

        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = false, peers = emptyMap())
        runCurrent()
        assertFalse(controller.speaking.value.self)
    }

    @Test
    fun speaking_noCurrentCall_isNone() = callTest {
        val service = RecordingCallService()
        service.audioLevels.value = AudioLevels(self = 0.5f, selfSpeaking = true, peers = mapOf(alicePeer to 0.5f))
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        assertEquals(Speaking.NONE, controller.speaking.value)
    }

    @Test
    fun showCameras_shownAccount_watchedOnce_andHiddenOneStopped() = callTest {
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
    fun setOnScreen_appLeavesTheScreen_camerasStopUntilItReturns() = callTest {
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
    fun stopWatchingStreams_poppedOutScreen_isKept() = callTest {
        val bob = AccountId("b")
        val service = RecordingCallService()
        service.current.value =
            call(watching = mapOf(alice to setOf(SourceKind.SCREEN, SourceKind.CAMERA), bob to setOf(SourceKind.SCREEN)))
        val controller = newController(service, RecordingMedia(), newPrefs())
        controller.popOut(CallVideoKey(bob, SourceKind.SCREEN), StreamWindowStart.Window)

        controller.stopWatchingStreams()
        runCurrent()

        assertEquals(listOf(Triple(alice, SourceKind.SCREEN, false)), service.watches)
    }

    @Test
    fun talker_shortRemark_keepsWhoSpokeBefore() = callTest {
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
    fun shareScreen_streamSoundAllButYapYap_publishesScreenThenDesktopSound() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        val sound = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        media.soundResult = OpenResult.Opened(sound)
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), shareQuality)
        runCurrent()

        assertEquals(listOf<DesktopAudio>(DesktopAudio.AllButOurs), media.desktopTargets)
        assertEquals(
            listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen, SourceKind.SCREEN_AUDIO to sound),
            service.publishes,
        )
        assertTrue(errors.all.isEmpty())
    }

    @Test
    fun shareScreen_desktopAudioUnavailable_sharesScreenWithoutSoundOrError() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        val controller = newController(service, media, prefs, desktopAudio = false)
        assertEndsAtOnce { controller.shareScreen(MediaDeviceId("screen-1"), shareQuality) }

        assertTrue(media.desktopTargets.isEmpty())
        assertEquals(listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen), service.publishes)
        assertTrue(errors.all.isEmpty())
    }

    @Test
    fun start_savedVideoPrefs_handsVideoSettingsToMedia() = callTest {
        val media = RecordingMedia()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(screenCodec = CodecChoice.AV1, dataLimitMbps = 4.0) }
        startController(newController(RecordingCallService(), media, prefs))

        assertEquals(
            listOf(VideoSettings(screenCodec = VideoCodec.AV1, uploadBudget = Bitrate(4_000_000))),
            media.videoSettings,
        )
        assertTrue(errors.all.isEmpty())
    }

    @Test
    fun start_savedVoiceData_handsTheLimitToMediaAndEachChangeOfIt() = callTest {
        val media = RecordingMedia()
        val prefs = newPrefs()
        updateVoice(prefs) { copy(voiceData = VoiceData.LESS) }
        startController(newController(RecordingCallService(), media, prefs))

        updateVoice(prefs) { copy(voiceData = VoiceData.FULL) }
        runCurrent()

        assertEquals(listOf(Bitrate(16_000), null), media.voiceLimits)
    }

    @Test
    fun shareScreen_savedQuality_opensTheSavedStreamFormat() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Cancelled
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamResolution = StreamResolution.P720, streamFrameRate = StreamFrameRate.FPS_15) }
        val controller = newController(service, media, prefs)
        controller.shareScreen(MediaDeviceId("screen-1"), controller.savedStreamQuality())
        runCurrent()

        assertEquals(listOf(VideoFormat(MediaSize(1280, 720), 15)), media.openedFormats)
        assertEquals(listOf(VideoContent.DETAIL), media.openedContents)
    }

    @Test
    fun shareScreen_qualityGiven_opensItAndSavesOnlyItsPriority() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Cancelled
        val prefs = newPrefs()
        val quality = StreamQuality(StreamResolution.SOURCE, StreamFrameRate.FPS_60, StreamPriority.MOTION)
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), quality)
        runCurrent()

        assertEquals(listOf(VideoFormat(null, 60)), media.openedFormats)
        assertEquals(listOf(VideoContent.MOTION), media.openedContents)
        assertEquals(VoicePrefs(streamPriority = StreamPriority.MOTION), prefs.prefs.value.voice)
    }

    @Test
    fun shareScreen_pickerDismissed_publishesNothingAndSaysNothing() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Cancelled
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        val controller = newController(service, media, prefs)
        assertEndsAtOnce { controller.shareScreen(MediaDeviceId("screen-1"), shareQuality) }

        assertTrue(service.publishes.isEmpty())
        assertEquals(emptyList(), media.desktopTargets)
        assertTrue(errors.all.isEmpty())
    }

    @Test
    fun shareScreen_streamSoundOff_opensNoDesktopSound() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.OFF) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), shareQuality, AudioAppId("app-1"))
        runCurrent()

        assertEquals(emptyList(), media.desktopTargets)
        assertEquals(listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen), service.publishes)
    }

    @Test
    fun shareScreen_streamSoundOneApp_opensChosenApp() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        val sound = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        media.soundResult = OpenResult.Opened(sound)
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.ONE_APP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), shareQuality, AudioAppId("app-1"))
        runCurrent()

        assertEquals(listOf<DesktopAudio>(DesktopAudio.App(AudioAppId("app-1"))), media.desktopTargets)
        assertEquals(
            listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen, SourceKind.SCREEN_AUDIO to sound),
            service.publishes,
        )
    }

    @Test
    fun shareScreen_streamSoundOneAppWithoutApp_opensNoDesktopSound() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        media.screenResult = OpenResult.Opened(LocalSourceId(Uuid.random()))
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.ONE_APP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), shareQuality, null)
        runCurrent()

        assertEquals(emptyList(), media.desktopTargets)
        assertEquals(1, service.publishes.size)
    }

    @Test
    fun toggleFocus_twice_clearsFocus() = callTest {
        val controller = newController(RecordingCallService(), RecordingMedia(), newPrefs())
        startController(controller)

        controller.toggleFocus(aliceScreen)
        assertEquals(aliceScreen, controller.focused.value)

        controller.toggleFocus(aliceScreen)
        assertNull(controller.focused.value)
    }

    @Test
    fun popOut_focusedScreen_clearsFocus() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.toggleFocus(aliceScreen)
        controller.popOut(aliceScreen, StreamWindowStart.Window)

        assertNull(controller.focused.value)
        assertEquals(mapOf(aliceScreen to StreamWindowStart.Window), controller.poppedOut.value)
    }

    @Test
    fun popOut_camera_throws() = callTest {
        assertFailsWith<IllegalArgumentException> {
            newController(RecordingCallService(), RecordingMedia(), newPrefs()).popOut(aliceCamera, StreamWindowStart.Window)
        }
    }

    @Test
    fun bringBack_poppedScreen_focusesIt() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen, StreamWindowStart.Window)
        controller.bringBack(aliceScreen)

        assertEquals(emptyMap(), controller.poppedOut.value)
        assertEquals(aliceScreen, controller.focused.value)
    }

    @Test
    fun watchStream_nothingFocused_focusesTheScreen() = callTest {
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
    fun watchStream_cameraFocused_keepsTheCamera() = callTest {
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
    fun stopWatchingStream_poppedOutScreen_dropsItEverywhere() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen, StreamWindowStart.Window)
        controller.toggleFocus(aliceScreen)
        controller.stopWatchingStream(alice)

        assertNull(controller.focused.value)
        assertEquals(emptyMap(), controller.poppedOut.value)
    }

    @Test
    fun streamEnds_poppedOutScreen_isDropped() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen, StreamWindowStart.Window)
        runCurrent()
        assertEquals(mapOf(aliceScreen to StreamWindowStart.Window), controller.poppedOut.value)

        service.calls.value = roomWith(streaming = false)
        runCurrent()

        assertEquals(emptyMap(), controller.poppedOut.value)
    }

    @Test
    fun turn_watchedScreen_lastsWhileItIsWatched() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.turn(aliceScreen, clockwise = false)
        controller.popOut(aliceScreen, StreamWindowStart.Fullscreen)
        controller.bringBack(aliceScreen)
        runCurrent()
        assertEquals(mapOf(aliceScreen to Turn.ThreeQuarters), controller.turns.value)

        controller.stopWatchingStream(alice)
        assertEquals(emptyMap(), controller.turns.value)
    }

    @Test
    fun turn_streamEnds_isForgotten() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.turn(aliceScreen, clockwise = true)
        service.calls.value = roomWith(streaming = false)
        runCurrent()

        assertEquals(emptyMap(), controller.turns.value)
    }

    @Test
    fun leave_noCurrentCall_clearsAllViewState() = callTest {
        val service = RecordingCallService()
        service.current.value = watchingScreen()
        service.calls.value = roomWith(camera = true, streaming = true)
        val controller = newController(service, RecordingMedia(), newPrefs())
        startController(controller)

        controller.popOut(aliceScreen, StreamWindowStart.Window)
        controller.toggleFocus(aliceCamera)
        runCurrent()
        service.current.value = null
        runCurrent()

        assertNull(controller.focused.value)
        assertEquals(emptyMap(), controller.poppedOut.value)
    }

    @Test
    fun videoSettings_codecAndBudget_mapToCoreTypes() {
        val prefs = VoicePrefs(cameraCodec = CodecChoice.VP8, screenCodec = CodecChoice.AUTO, dataLimitMbps = 8.0)

        assertEquals(
            VideoSettings(cameraCodec = VideoCodec.VP8, screenCodec = null, uploadBudget = Bitrate(8_000_000)),
            prefs.videoSettings(),
        )
        assertEquals(VideoSettings(), VoicePrefs().videoSettings())
    }
}
