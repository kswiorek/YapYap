package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class DefaultMediaTest {

    private val mic = MediaDevice(MediaDeviceId("mic-1"), MediaDeviceKind.MIC, "Built-in microphone")
    private val speaker = MediaDevice(MediaDeviceId("speaker-1"), MediaDeviceKind.SPEAKER, "Built-in speaker")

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
    fun closeSource_knownSource_closesTrackAndLocalBecomesNull() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")
        val source = media.addLocal(track)

        media.closeSource(source)

        runCurrent()

        assertTrue(track.closed)
        assertNull(media.local(source))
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
        val options = AudioOptions(echoCancellation = false, noiseSuppression = true, autoGainControl = false)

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
    fun setReceivingAudio_false_disablesRemoteAudio_andLeavesVideoAlone() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        media.setReceivingAudio(true)
        val audio = FakeTrack("remote-audio")
        val video = FakeTrack("remote-video", WebRtcMedia.TrackType.VIDEO)
        media.remoteAdded(audio)
        media.remoteAdded(video)

        media.setReceivingAudio(false)

        runCurrent()

        assertFalse(audio.enabled)
        runCurrent()
        assertTrue(video.enabled)
    }

    @Test
    fun remoteAdded_audioWhileReceivingOff_arrivesDisabled() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val audio = FakeTrack("remote-audio")

        media.remoteAdded(audio)

        runCurrent()

        assertFalse(audio.enabled)
    }

    @Test
    fun remoteAdded_audioWhileReceivingOn_arrivesEnabled() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        media.setReceivingAudio(true)
        val audio = FakeTrack("remote-audio")
        audio.enable(false)

        media.remoteAdded(audio)

        runCurrent()

        assertTrue(audio.enabled)
    }

    @Test
    fun setReceivingAudio_true_reenablesExistingRemoteAudio() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val audio = FakeTrack("remote-audio")
        media.remoteAdded(audio)
        runCurrent()
        assertFalse(audio.enabled)

        media.setReceivingAudio(true)

        runCurrent()

        assertTrue(audio.enabled)
    }

    @Test
    fun remoteAdded_thenRemoteTrack_returnsTheTrack() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")

        val stream = media.remoteAdded(track)

        assertSame(track, media.remoteTrack(stream))
    }

    @Test
    fun remoteEnded_thenRemoteTrack_isNullAndTrackStaysOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope, EmptyCoroutineContext)
        val track = FakeTrack("mic")
        val stream: RemoteStreamId = media.remoteAdded(track)

        media.remoteEnded(stream)

        assertNull(media.remoteTrack(stream))
        runCurrent()
        assertFalse(track.closed)
    }

    @Test
    fun close_closesEveryLocalTrackAndTheNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope, EmptyCoroutineContext)
        val mic = FakeTrack("mic")
        val camera = FakeTrack("camera")
        media.addLocal(mic)
        media.addLocal(camera)

        media.close()

        runCurrent()

        assertTrue(mic.closed)
        runCurrent()
        assertTrue(camera.closed)
        runCurrent()
        assertTrue(native.closed)
    }
}
