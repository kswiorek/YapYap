package org.yapyap.media

import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.VideoLimit
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.VoiceLimit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class DefaultMediaTest {

    private val mic = MediaDevice(MediaDeviceId("mic-1"), MediaDeviceKind.MIC, "Built-in microphone")
    private val speaker = MediaDevice(MediaDeviceId("speaker-1"), MediaDeviceKind.SPEAKER, "Built-in speaker")

    @Test
    fun speech_voiceOnly_silentUntilTheDetectorHearsSpeechAndNeverReadsLevels() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, MediaConfig(voiceActivityThreshold = 0.7))
        var levelsRead = false
        val heard = mutableListOf<Boolean>()
        backgroundScope.launch {
            media.speech(VoiceGate.VoiceActivity(), flow { levelsRead = true }).collect { heard += it }
        }
        runCurrent()

        native.speech.emit(true)
        runCurrent()
        native.speech.emit(false)
        runCurrent()

        assertEquals(listOf(false, true, false), heard)
        assertEquals(listOf(0.7), native.voiceThresholds)
        assertFalse(levelsRead)
    }

    @Test
    fun speech_voiceCheckWithoutDetector_passesSoOnlyLoudnessGates() = runTest {
        val native = FakeMediaNative().apply { noVoiceDetector = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        assertEquals(listOf(true), media.speech(VoiceGate.VoiceActivity(), emptyFlow()).toList())
        assertEquals(
            listOf(false, true),
            media.speech(VoiceGate.VoiceActivity(loudness = 0.2), flow { emit(0.1); emit(0.3) }).toList(),
        )
    }

    @Test
    fun speech_neitherCheck_alwaysOn() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)

        assertEquals(listOf(true), media.speech(VoiceGate.VoiceActivity(voice = false), emptyFlow()).toList())
        assertEquals(
            listOf(true),
            media.speech(VoiceGate.VoiceActivity(voice = false, loudness = 0.0), emptyFlow()).toList(),
        )
    }

    @Test
    fun speech_loudness_opensAtTheThresholdAndClosesAfterTheHangover() = runTest {
        val config = MediaConfig(voiceActivityHangover = 400.milliseconds)
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext, config, testScheduler.timeSource)
        val levels = MutableSharedFlow<Double>()
        val heard = mutableListOf<Boolean>()
        backgroundScope.launch {
            media.speech(VoiceGate.VoiceActivity(voice = false, loudness = 0.2), levels).collect { heard += it }
        }
        runCurrent()

        levels.emit(0.1)
        levels.emit(0.2)
        advanceTimeBy(300.milliseconds)
        levels.emit(0.05)
        runCurrent()
        assertEquals(listOf(false, true), heard)

        advanceTimeBy(200.milliseconds)
        levels.emit(0.05)
        runCurrent()
        assertEquals(listOf(false, true, false), heard)
    }

    @Test
    fun speech_loudnessWithInputGain_comparesTheLevelWithoutIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.setInputGain(5.0)
        val quiet = FloatArray(480) { 0.1f * Short.MAX_VALUE }
        val stage = native.inputGain.Stage()
        repeat(11) { stage.process(quiet.size, 1, { frame, _ -> quiet[frame] }, { _, _, _ -> }) }

        val heard = media.speech(VoiceGate.VoiceActivity(voice = false, loudness = 0.2), flowOf(0.5)).toList()

        assertEquals(listOf(false), heard)
    }

    @Test
    fun setInputGain_outOfRange_throwsIllegalArgument() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)

        assertFailsWith<IllegalArgumentException> { media.setInputGain(5.1) }
        assertFailsWith<IllegalArgumentException> { media.setInputGain(-0.1) }
    }

    @Test
    fun speech_bothChecks_sendsOnlyWhileBothAgree() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, MediaConfig(), testScheduler.timeSource)
        val levels = MutableSharedFlow<Double>()
        val heard = mutableListOf<Boolean>()
        backgroundScope.launch {
            media.speech(VoiceGate.VoiceActivity(voice = true, loudness = 0.2), levels).collect { heard += it }
        }
        runCurrent()

        levels.emit(0.5)
        runCurrent()
        assertEquals(listOf(false), heard)

        native.speech.emit(true)
        runCurrent()
        assertEquals(listOf(false, true), heard)
    }

    @Test
    fun devices_notCollected_neverListsDevices() = runTest {
        val native = FakeMediaNative()
        native.setDevices(listOf(mic))

        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        testScheduler.runCurrent()

        assertEquals(0, native.activeCollectors)
        assertEquals(emptyList(), media.devices.value)
    }

    @Test
    fun devices_collected_followsTheNativeList() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        backgroundScope.launch { media.devices.collect {} }
        testScheduler.runCurrent()

        native.setDevices(listOf(mic))
        testScheduler.runCurrent()
        assertEquals(listOf(mic), media.devices.value)

        native.setDevices(listOf(mic, speaker))
        testScheduler.runCurrent()
        assertEquals(listOf(mic, speaker), media.devices.value)
    }

    @Test
    fun devices_collectorGone_stopsListing() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val collector = backgroundScope.launch { media.devices.collect {} }
        testScheduler.runCurrent()
        assertEquals(1, native.activeCollectors)

        collector.cancel()
        testScheduler.runCurrent()

        assertEquals(0, native.activeCollectors)
    }

    @Test
    fun addLocal_thenLocal_returnsTheSameTrack() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")

        val source = media.addLocal(track)

        assertSame(track, media.local(source))
    }

    @Test
    fun addLocal_twice_givesDistinctIds() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)

        val first = media.addLocal(FakeTrack("mic"))
        val second = media.addLocal(FakeTrack("mic"))

        assertNotEquals(first, second)
    }

    @Test
    fun closeSource_unknownSource_leavesOtherTracksOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")
        val source = media.addLocal(track)

        media.closeSource(LocalSourceId(Uuid.random()))

        runCurrent()

        assertFalse(track.closed)
        assertSame(track, media.local(source))
    }

    @Test
    fun openMic_returnsIdWhoseLocalIsTheNativeTrack() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        val source = media.openMic(AudioOptions())

        assertSame(native.openedMics.single(), media.local(assertNotNull(source)))
    }

    @Test
    fun openMic_passesTheOptionsToTheNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val options = AudioOptions(echoCancellation = false, noiseSuppression = true, autoGain = AutoGain.OFF)

        media.openMic(options)

        assertEquals(listOf(options), native.micOptions)
    }

    @Test
    fun openMic_nativeThrows_returnsNull() = runTest {
        val native = FakeMediaNative().apply { micFails = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        assertNull(media.openMic(AudioOptions()))
    }

    @Test
    fun setSourceEnabled_false_disablesThatTrack() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertNotNull(media.openMic(AudioOptions()))

        media.setSourceEnabled(source, false)
        runCurrent()

        assertFalse(native.openedMics.single().enabled)
    }

    @Test
    fun setSourceEnabled_whileACameraOpenHoldsTheQueue_returnsAndAppliesAfterIt() = runTest {
        val gate = CompletableDeferred<Unit>()
        val native = FakeMediaNative().apply { cameraGate = gate }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertNotNull(media.openMic(AudioOptions()))
        launch { media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION) }
        runCurrent()

        media.setSourceEnabled(source, false)
        runCurrent()
        assertTrue(native.openedMics.single().enabled)

        gate.complete(Unit)
        runCurrent()
        assertFalse(native.openedMics.single().enabled)
    }

    @Test
    fun stalled_nativeCallRunsPastItsLimit_isTrueUntilItReturns() = runTest {
        val gate = CompletableDeferred<Unit>()
        val native = FakeMediaNative().apply { cameraGate = gate }
        val config = MediaConfig(nativeCallStall = 10.seconds, pickerTimeout = 30.seconds)
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, config)
        launch { media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION) }
        runCurrent()

        // An open may wait for the picker: it gets the picker's time on top.
        advanceTimeBy(39.seconds)
        assertFalse(media.stalled.value)
        advanceTimeBy(2.seconds)
        assertTrue(media.stalled.value)

        gate.complete(Unit)
        runCurrent()
        assertFalse(media.stalled.value)
    }

    @Test
    fun stalled_shortCallsInARow_neverStall() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, MediaConfig(nativeCallStall = 10.seconds))
        val source = assertNotNull(media.openMic(AudioOptions()))

        repeat(5) {
            media.setSourceEnabled(source, it % 2 == 0)
            advanceTimeBy(4.seconds)
        }

        assertFalse(media.stalled.value)
    }

    @Test
    fun stop_whileStalled_returnsWithoutTouchingTheNativeStack() = runTest {
        val native = FakeMediaNative().apply { cameraGate = CompletableDeferred() }
        val config = MediaConfig(nativeCallStall = 10.seconds, pickerTimeout = 30.seconds)
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, config)
        assertNotNull(media.openMic(AudioOptions()))
        backgroundScope.launch { media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION) }
        runCurrent()

        val stopped = async { media.stop() }
        advanceTimeBy(41.seconds)

        assertTrue(stopped.isCompleted)
        assertFalse(native.closed)
        assertFalse(native.openedMics.single().closed)
    }

    @Test
    fun setSourceEnabled_afterClose_leavesTheTrackAlone() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertNotNull(media.openMic(AudioOptions()))
        media.close(source)

        media.setSourceEnabled(source, false)

        assertTrue(native.openedMics.single().enabled)
    }

    @Test
    fun remoteAdded_anyKind_arrivesDisabled() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val audio = FakeTrack("remote-audio")
        val video = FakeTrack("remote-video", WebRtcMedia.TrackType.VIDEO)

        media.remoteAdded(audio, audio.id)
        media.remoteAdded(video, video.id)
        runCurrent()

        assertFalse(audio.enabled)
        assertFalse(video.enabled)
    }

    @Test
    fun setStreamVolume_registeredAudioTrack_reachesNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("remote-audio")
        val id = media.remoteAdded(track, track.id)

        media.setStreamVolume(id, 0.5)
        runCurrent()

        assertEquals(listOf<Pair<WebRtcMedia.AudioTrack, Double>>(track to 0.5), native.volumes)
    }

    @Test
    fun setStreamVolume_unknownStream_isIgnored() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        media.setStreamVolume(RemoteStreamId(Uuid.random()), 0.5)
        runCurrent()

        assertTrue(native.volumes.isEmpty())
    }

    @Test
    fun setStreamEnabled_switchesOnlyThatStream() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val first = FakeTrack("first")
        val second = FakeTrack("second")
        val firstId = media.remoteAdded(first, first.id)
        media.remoteAdded(second, second.id)

        media.setStreamEnabled(firstId, true)
        runCurrent()

        assertTrue(first.enabled)
        assertFalse(second.enabled)

        media.setStreamEnabled(firstId, false)
        runCurrent()

        assertFalse(first.enabled)
    }

    @Test
    fun setStreamEnabled_endedStream_isIgnored() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("remote-audio")
        val id = media.remoteAdded(track, track.id)
        runCurrent()
        media.remoteEnded(id)

        media.setStreamEnabled(id, true)
        runCurrent()

        assertFalse(track.enabled)
    }

    @Test
    fun remoteAdded_thenRemoteTrack_returnsTheTrack() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")

        val stream = media.remoteAdded(track, track.id)

        assertSame(track, media.remoteTrack(stream))
    }

    @Test
    fun remoteEnded_thenRemoteTrack_isNullAndTrackStaysOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")
        val stream: RemoteStreamId = media.remoteAdded(track, track.id)

        media.remoteEnded(stream)

        assertNull(media.remoteTrack(stream))
        runCurrent()
        assertFalse(track.closed)
    }

    @Test
    fun openMic_afterClose_returnsNull() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.stop()

        assertNull(media.openMic(AudioOptions()))
        runCurrent()
        assertTrue(native.openedMics.isEmpty())
    }

    @Test
    fun setCaptureDevice_noMicOpen_switchesInactive() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val device = MediaDeviceId("mic:test")

        media.setCaptureDevice(device)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(device to false), native.recordingDevices)
    }

    @Test
    fun setCaptureDevice_afterOpenMic_switchesActive() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.openMic(AudioOptions())
        val device = MediaDeviceId("mic:test")

        media.setCaptureDevice(device)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(device to true), native.recordingDevices)
    }

    @Test
    fun setCaptureDevice_afterMicClosed_switchesInactive() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertNotNull(media.openMic(AudioOptions()))
        media.closeSource(source)
        runCurrent()
        val device = MediaDeviceId("mic:test")

        media.setCaptureDevice(device)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(device to false), native.recordingDevices)
    }

    @Test
    fun setCaptureDevice_null_passesNullToNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        media.setCaptureDevice(null)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(null to false), native.recordingDevices)
    }

    @Test
    fun setPlayoutDevice_withRemoteAudio_switchesActive() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.remoteAdded(FakeTrack("remote-audio"), "remote-audio")
        val device = MediaDeviceId("speaker:test")

        media.setPlayoutDevice(device)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(device to true), native.playoutDevices)
    }

    @Test
    fun setPlayoutDevice_withoutRemoteAudio_switchesInactive() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.remoteAdded(FakeTrack("remote-video", WebRtcMedia.TrackType.VIDEO), "remote-video")
        val device = MediaDeviceId("speaker:test")

        media.setPlayoutDevice(device)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(device to false), native.playoutDevices)
    }

    @Test
    fun setPlayoutDevice_null_passesNullToNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        media.setPlayoutDevice(null)
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(null to false), native.playoutDevices)
    }

    @Test
    fun audioDevicesChange_followsThemWithWhatIsActive() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        runCurrent()

        native.audioDeviceChanges.emit(Unit)
        media.remoteAdded(FakeTrack("remote-audio"), "remote-audio")
        native.audioDeviceChanges.emit(Unit)
        runCurrent()

        assertEquals(true, native.followed.last().second)
        assertEquals(2, native.followed.size)
        assertTrue(native.followed.none { (recording, _) -> recording })
    }

    @Test
    fun setDialingTone_onAndOff_playsAndStopsIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        media.setDialingTone(true)
        media.setDialingTone(false)
        runCurrent()

        assertEquals(listOf(true, false), native.tones)
    }

    @Test
    fun close_closesEveryLocalTrackAndTheNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val mic = FakeTrack("mic")
        val camera = FakeTrack("camera")
        media.addLocal(mic)
        media.addLocal(camera)

        media.stop()

        runCurrent()

        assertTrue(mic.closed)
        runCurrent()
        assertTrue(camera.closed)
        runCurrent()
        assertTrue(native.closed)
    }

    @Test
    fun open_connectedCamera_returnsOpenedWithItsTrack() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val device = MediaDeviceId("camera-1")

        val result = media.open(device, VideoFormat.CAMERA_720P, VideoContent.MOTION)

        val opened = assertIs<OpenResult.Opened>(result)
        assertSame(native.openedCameras.single(), media.local(opened.source))
        assertEquals(listOf(device to VideoFormat.CAMERA_720P), native.cameraOpens)
    }

    @Test
    fun open_videoTheSystemEndsAgainOrOnceClosed_isNotReportedAgain() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val ended = mutableListOf<LocalSourceId>()
        backgroundScope.launch { media.endedSources.collect { ended += it } }
        val screen = MediaDeviceId("screen-1")

        val endedTwice = assertIs<OpenResult.Opened>(media.open(screen, VideoFormat.CAMERA_720P, VideoContent.DETAIL))
        native.endVideo()
        native.endVideo()
        testScheduler.runCurrent()
        val closedFirst = assertIs<OpenResult.Opened>(media.open(screen, VideoFormat.CAMERA_720P, VideoContent.DETAIL))
        media.closeSource(closedFirst.source)
        native.endVideo()
        testScheduler.runCurrent()

        assertEquals(listOf(endedTwice.source), ended)
    }

    @Test
    fun open_videoTheSystemEnds_closesItsSourceAndReportsIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val ended = mutableListOf<LocalSourceId>()
        backgroundScope.launch { media.endedSources.collect { ended += it } }
        val opened = assertIs<OpenResult.Opened>(
            media.open(MediaDeviceId("screen-1"), VideoFormat.CAMERA_720P, VideoContent.DETAIL),
        )

        native.endVideo()
        testScheduler.runCurrent()

        assertEquals(listOf(opened.source), ended)
        assertFalse(media.isOpen(opened.source))
        assertTrue(native.openedCameras.single().closed)
    }

    @Test
    fun open_cameraGone_returnsDeviceGone() = runTest {
        val native = FakeMediaNative().apply { cameraGone = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        val result = media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)

        assertEquals(OpenResult.DeviceGone, result)
        assertTrue(native.openedCameras.isEmpty())
    }

    @Test
    fun open_cameraFails_returnsFailed() = runTest {
        val native = FakeMediaNative().apply { cameraFails = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        val result = media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)

        assertEquals(OpenResult.Failed, result)
        assertTrue(native.openedCameras.isEmpty())
    }

    @Test
    fun open_nativeError_returnsFailed_andLaterCallsStillRun() = runTest {
        val native = FakeMediaNative().apply { cameraNativeError = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        val result = media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)

        assertEquals(OpenResult.Failed, result)
        assertNotNull(media.openMic(AudioOptions()))
    }

    @Test
    fun open_callerCancelled_closesTheCameraOpenedForNobody() = runTest {
        val gate = CompletableDeferred<Unit>()
        val native = FakeMediaNative().apply { cameraGate = gate }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val opening = launch { media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION) }
        runCurrent()

        opening.cancel()
        gate.complete(Unit)
        runCurrent()

        assertTrue(native.openedCameras.single().closed)
    }

    @Test
    fun showVideo_openCamera_addsARenderer_andCloseRemovesIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertIs<OpenResult.Opened>(media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)).source
        val camera = native.openedCameras.single()

        val shown = assertNotNull(media.showVideo(source) {})
        runCurrent()
        assertEquals(1, native.sinks[camera]?.size)

        shown.close()
        shown.close()
        runCurrent()
        assertEquals(0, native.sinks[camera]?.size)
    }

    @Test
    fun showVideo_sourceClosed_removesTheRendererBeforeTheTrackCloses() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertIs<OpenResult.Opened>(media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)).source
        val camera = native.openedCameras.single()
        val shown = assertNotNull(media.showVideo(source) {})

        media.close(source)
        runCurrent()

        assertEquals(0, native.sinks[camera]?.size)
        assertTrue(camera.closed)
        shown.close()
        runCurrent()
        assertEquals(0, native.sinks[camera]?.size)
    }

    @Test
    fun showVideo_streamEnded_removesTheRenderer_andLeavesTheTrackOpen() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("camera", WebRtcMedia.TrackType.VIDEO)
        val stream = media.remoteAdded(track, track.id)
        assertNotNull(media.showVideo(stream) {})
        runCurrent()
        assertEquals(1, native.sinks[track]?.size)

        media.remoteEnded(stream)
        runCurrent()

        assertEquals(0, native.sinks[track]?.size)
        assertFalse(track.closed)
        assertNull(media.showVideo(stream) {})
    }

    @Test
    fun showVideo_sharedScreenStandsStill_startsWithWhatItShows() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, MediaConfig(), testScheduler.timeSource)
        val received = FakeTrack("random", WebRtcMedia.TrackType.VIDEO)
        val stream = media.remoteAdded(received, "screen")
        val screen = MediaDeviceId("screen:0")
        val own = assertIs<OpenResult.Opened>(media.open(screen, VideoFormat(null, 30), VideoContent.DETAIL)).source
        runCurrent()
        for (track in listOf(received, native.openedCameras.single())) {
            native.sinks.getValue(track).single()(PlainFrame(1))
            advanceTimeBy(1.seconds)
            native.sinks.getValue(track).single()(PlainFrame(2))
        }

        val shown = mutableListOf<Byte>()
        val renderer: (VideoFrame) -> Unit = { frame -> shown += ByteArray(16).also(frame::writeBgra).toSet().single() }
        media.showVideo(stream, renderer)
        media.showVideo(own, renderer)
        runCurrent()

        assertEquals(listOf<Byte>(2, 2), shown)
    }

    @Test
    fun showVideo_receivedCamera_isNotCopied() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val camera = FakeTrack("random", WebRtcMedia.TrackType.VIDEO)

        media.remoteAdded(camera, "camera")
        runCurrent()

        assertNull(native.sinks[camera])
    }

    @Test
    fun remoteEnded_sharedScreen_leavesNothingOnItsTrack() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val screen = FakeTrack("random", WebRtcMedia.TrackType.VIDEO)
        val stream = media.remoteAdded(screen, "screen")
        media.showVideo(stream) {}
        runCurrent()
        assertEquals(2, native.sinks[screen]?.size)

        media.remoteEnded(stream)
        runCurrent()

        assertEquals(0, native.sinks[screen]?.size)
    }

    @Test
    fun attached_screenStandsStill_goesOutAgainForWhoeverHasNoneYet() = runTest {
        val native = FakeMediaNative()
        val config = MediaConfig(stillPictureWait = 30.seconds)
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, config, testScheduler.timeSource)
        val screen = MediaDeviceId("screen:0")
        val source = assertIs<OpenResult.Opened>(media.open(screen, VideoFormat(null, 30), VideoContent.DETAIL)).source
        val still = native.stillPictures.single()
        val limit = VideoLimit(maxFrameRate = 5)
        media.limited(source, setOf(limit))
        runCurrent()
        val limited = media.limited(source, setOf(limit)).getValue(limit)

        for (sent in listOf(source, limited)) {
            advanceTimeBy(30.seconds)
            assertFalse(still.passes())
            media.attached(sent)
            assertTrue(still.passes())
        }
    }

    @Test
    fun open_screenThatStandsStill_isRepeatedForMotionOnly() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext, MediaConfig(), testScheduler.timeSource)
        for (content in listOf(VideoContent.DETAIL, VideoContent.MOTION)) {
            assertIs<OpenResult.Opened>(media.open(MediaDeviceId("screen:0"), VideoFormat(null, 30), content))
        }

        advanceTimeBy(1.hours)

        assertEquals(listOf(false, true), native.stillPictures.map { it.passes() })
        assertEquals(listOf(false, false), native.stillPictures.map { it.passes() })
    }

    @Test
    fun setVoiceLimit_bitrate_isTheVoiceLimitWithinWhatOpusTakes() = runTest {
        val config = MediaConfig(limitedVoicePacket = 40.milliseconds)
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext, config)

        media.setVoiceLimit(Bitrate(16_000))
        assertEquals(VoiceLimit(16_000, 40.milliseconds), media.voiceLimit.value)
        media.setVoiceLimit(Bitrate(1))
        assertEquals(6_000, media.voiceLimit.value?.maxBitrateBps)
        media.setVoiceLimit(null)
        assertNull(media.voiceLimit.value)
    }

    @Test
    fun open_systemPickerDismissed_cancelledAndNothingOpen() = runTest {
        val native = FakeMediaNative().apply { screenPickCancelled = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        assertEquals(
            OpenResult.Cancelled,
            media.open(MediaDeviceId("screen:0"), VideoFormat(MediaSize(1920, 1080), 30), VideoContent.DETAIL),
        )
    }

    @Test
    fun open_pickUnanswered_cancelledWithoutOpening() = runTest {
        val native = FakeMediaNative().apply { pickUnanswered = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        assertEquals(OpenResult.Cancelled, media.open(MediaDeviceId("screen:0"), VideoFormat.CAMERA_720P, VideoContent.DETAIL))
        assertTrue(native.cameraOpens.isEmpty())
    }

    @Test
    fun openDesktopAudio_opensASourceForTheTarget() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val app = DesktopAudio.App(AudioAppId("42"))

        val opened = assertIs<OpenResult.Opened>(media.openDesktopAudio(app))

        assertEquals(listOf<DesktopAudio>(app), native.desktopAudioOpens)
        assertTrue(media.isOpen(opened.source))
    }

    @Test
    fun openDesktopAudio_captureStops_closesItsSourceAndReportsIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val ended = mutableListOf<LocalSourceId>()
        backgroundScope.launch { media.endedSources.collect { ended += it } }
        val opened = assertIs<OpenResult.Opened>(media.openDesktopAudio(DesktopAudio.AllButOurs))

        native.endDesktopAudio()
        testScheduler.runCurrent()

        assertEquals(listOf(opened.source), ended)
        assertFalse(media.isOpen(opened.source))
        assertTrue(native.openedDesktopAudio.single().closed)
    }

    @Test
    fun openMic_microphoneStops_closesItsSourceAndReportsItOnce() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val ended = mutableListOf<LocalSourceId>()
        backgroundScope.launch { media.endedSources.collect { ended += it } }
        val source = assertNotNull(media.openMic(AudioOptions()))

        native.endMic()
        native.endMic()
        testScheduler.runCurrent()

        assertEquals(listOf(source), ended)
        assertFalse(media.isOpen(source))
        assertTrue(native.openedMics.single().closed)
    }

    @Test
    fun openDesktopAudio_platformWithoutCapture_failed() = runTest {
        val native = FakeMediaNative().apply { desktopAudioFails = true }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        assertEquals(OpenResult.Failed, media.openDesktopAudio(DesktopAudio.AllButOurs))
    }

    @Test
    fun setCaptureDevice_onlyDesktopAudioOpen_restartsNoMicrophone() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.openDesktopAudio(DesktopAudio.AllButOurs)

        media.setCaptureDevice(MediaDeviceId("mic:usb"))
        runCurrent()

        assertEquals(listOf<Pair<MediaDeviceId?, Boolean>>(MediaDeviceId("mic:usb") to false), native.recordingDevices)
    }

    @Test
    fun showVideo_audioSource_isNull() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertNotNull(media.openMic(AudioOptions()))

        assertNull(media.showVideo(source) {})
    }

    @Test
    fun close_openedCamera_closesTheTrackAndForgetsIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertIs<OpenResult.Opened>(media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)).source
        val track = native.openedCameras.single()

        media.close(source)
        runCurrent()

        assertTrue(track.closed)
        assertNull(media.local(source))

        // The call service closes a source through CallMedia instead.
        val mic = FakeTrack("mic")
        val micSource = media.addLocal(mic)

        media.closeSource(micSource)
        runCurrent()

        assertTrue(mic.closed)
        assertNull(media.local(micSource))
    }

    @Test
    fun encoding_openCamera_followsFormatAndSettings() = runTest {
        val native = FakeMediaNative().apply { hardware = setOf(VideoCodec.H264, VideoCodec.AV1) }
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val source = assertIs<OpenResult.Opened>(media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_720P, VideoContent.MOTION)).source

        val encoding = assertNotNull(media.encoding(source))

        assertEquals(listOf("video/AV1"), encoding.codecs)
        assertEquals(1_500_000, encoding.maxBitrateBps)
        assertEquals(30, encoding.maxFrameRate)
    }

    @Test
    fun encoding_afterSetVideoSettings_usesNewCodec() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val source = assertIs<OpenResult.Opened>(media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)).source

        media.setVideoSettings(VideoSettings(cameraCodec = VideoCodec.VP9))

        assertEquals(listOf("video/VP9"), assertNotNull(media.encoding(source)).codecs)
    }

    @Test
    fun open_screenForMotion_opensAndEncodesItForMotion() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)

        val source = openScreen(media, VideoContent.MOTION)

        assertEquals(listOf(VideoContent.MOTION), native.videoContents)
        assertEquals(SenderDegradation.FRAME_RATE, assertNotNull(media.encoding(source)).keep)
    }

    @Test
    fun limited_openScreen_opensASourceOfItsOwnEncodedWithinTheLimit() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, StandardTestDispatcher(testScheduler))
        val source = openScreen(media)
        val limit = VideoLimit(MediaSize(854, 480), maxFrameRate = 5, maxBitrate = Bitrate(150_000))

        assertEquals(emptyMap(), media.limited(source, setOf(limit)))
        runCurrent()

        val limited = media.limited(source, setOf(limit)).getValue(limit)
        val (asked, track) = native.limitedOpens.single()
        assertEquals(limit, asked)
        assertSame(track, media.local(limited))
        val encoding = assertNotNull(media.encoding(limited))
        assertEquals(5, encoding.maxFrameRate)
        assertEquals(150_000, encoding.maxBitrateBps)
        assertEquals(30, assertNotNull(media.encoding(source)).maxFrameRate)
    }

    @Test
    fun limited_limitTheVideoIsWithin_isTheSourceItself() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, StandardTestDispatcher(testScheduler))
        val source = openScreen(media)
        // 1080p at 30 fps is sent in 4 Mbps at the most.
        val within = VideoLimit(MediaSize(1920, 1080), maxFrameRate = 30, maxBitrate = Bitrate(4_000_000))
        val limits = setOf(VideoLimit.NONE, within, VideoLimit(maxFrameRate = 60))

        assertEquals(limits.associateWith { source }, media.limited(source, limits))
        assertTrue(native.limitedOpens.isEmpty())
    }

    @Test
    fun limited_sound_isTheSourceItselfWhileItIsOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, StandardTestDispatcher(testScheduler))
        val sound = media.addLocal(FakeTrack(SourceKind.SCREEN_AUDIO.trackId, WebRtcMedia.TrackType.AUDIO))
        val limits = setOf(VideoLimit.NONE, VideoLimit(maxBitrate = Bitrate(100_000)))

        assertEquals(limits.associateWith { sound }, media.limited(sound, limits))
        media.closeSource(sound)
        assertEquals(emptyMap(), media.limited(sound, limits))
    }

    @Test
    fun limited_limitsThatComeToTheSame_shareOneSource() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, StandardTestDispatcher(testScheduler))
        val source = openScreen(media)
        val slow = VideoLimit(maxFrameRate = 5)
        val alsoSlow = VideoLimit(MediaSize(2560, 1440), maxFrameRate = 5, maxBitrate = Bitrate(16_000_000))
        val opened = async { media.limitedOpened.first() }
        runCurrent()

        media.limited(source, setOf(slow, alsoSlow))
        runCurrent()

        assertTrue(opened.isCompleted)
        assertEquals(1, native.limitedOpens.size)
        val limited = media.limited(source, setOf(slow, alsoSlow))
        assertEquals(limited.getValue(slow), limited.getValue(alsoSlow))
    }

    @Test
    fun setVideoSettings_uploadBudget_isTheTransportsUntilLifted() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        assertNull(media.uploadBudget.value)

        media.setVideoSettings(VideoSettings(uploadBudget = Bitrate(100_000)))
        assertEquals(100_000, media.uploadBudget.value)
        media.setVideoSettings(VideoSettings(uploadBudget = Bitrate(Long.MAX_VALUE)))
        assertEquals(Int.MAX_VALUE, media.uploadBudget.value)
        media.setVideoSettings(VideoSettings())
        assertNull(media.uploadBudget.value)
    }

    @Test
    fun limited_sound_isTheSourceItselfWhileOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val sound = media.addLocal(FakeTrack("screen-audio"))
        val limits = setOf(VideoLimit.NONE, VideoLimit(maxFrameRate = 5))

        assertEquals(limits.associateWith { sound }, media.limited(sound, limits))
        media.close(sound)

        assertEquals(emptyMap(), media.limited(sound, limits))
    }

    @Test
    fun limited_askedAgain_keepsTheIdAndEndsTheLimitsLeftOut() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, StandardTestDispatcher(testScheduler))
        val source = openScreen(media)
        val slow = VideoLimit(maxFrameRate = 5)
        val slower = VideoLimit(maxFrameRate = 10)
        media.limited(source, setOf(slow, slower))
        runCurrent()
        val first = media.limited(source, setOf(slow, slower))

        val second = media.limited(source, setOf(slow))
        runCurrent()

        assertEquals(setOf(slow, slower), first.keys)
        assertEquals(mapOf(slow to first.getValue(slow)), second)
        assertNull(media.local(first.getValue(slower)))
        assertEquals(listOf(slow to false, slower to true), native.limitedOpens.map { (limit, track) -> limit to track.closed })
    }

    @Test
    fun limited_sourceClosed_endsWithIt() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, StandardTestDispatcher(testScheduler))
        val source = openScreen(media)
        val limit = VideoLimit(maxFrameRate = 5)
        media.limited(source, setOf(limit))
        runCurrent()
        val limited = media.limited(source, setOf(limit)).getValue(limit)

        media.close(source)
        runCurrent()

        assertNull(media.local(limited))
        assertNull(media.encoding(limited))
        assertTrue(native.limitedOpens.single().second.closed)
        assertEquals(emptyMap(), media.limited(source, setOf(limit)))
    }

    @Test
    fun limited_droppedWhileOpening_leavesNothingOpen() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, StandardTestDispatcher(testScheduler))
        val source = openScreen(media)
        media.limited(source, setOf(VideoLimit(maxFrameRate = 5)))

        media.limited(source, emptySet())
        runCurrent()

        assertTrue(native.limitedOpens.all { (_, track) -> track.closed })
    }

    private suspend fun openScreen(media: DefaultMedia, content: VideoContent = VideoContent.DETAIL): LocalSourceId =
        assertIs<OpenResult.Opened>(
            media.open(MediaDeviceId("screen-1"), VideoFormat(MediaSize(1920, 1080), 30), content),
        ).source

    @Test
    fun encoding_closedSource_isNull() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val source = assertIs<OpenResult.Opened>(media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)).source

        media.close(source)

        assertNull(media.encoding(source))
    }

    @Test
    fun encoding_micSource_isNull() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val source = assertNotNull(media.openMic(AudioOptions()))

        assertNull(media.encoding(source))
    }

    @Test
    fun open_afterStop_returnsFailed() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        media.stop()

        val result = media.open(MediaDeviceId("camera-1"), VideoFormat.CAMERA_360P, VideoContent.MOTION)
        runCurrent()

        assertEquals(OpenResult.Failed, result)
        assertTrue(native.cameraOpens.isEmpty())
    }
}
