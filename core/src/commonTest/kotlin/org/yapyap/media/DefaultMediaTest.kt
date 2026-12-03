package org.yapyap.media

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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

        val media = DefaultMedia(native, backgroundScope)
        testScheduler.runCurrent()

        assertEquals(0, native.activeCollectors)
        assertEquals(emptyList(), media.devices.value)
    }

    @Test
    fun devices_collected_followsTheNativeList() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope)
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
        val media = DefaultMedia(native, backgroundScope)
        val collector = backgroundScope.launch { media.devices.collect {} }
        testScheduler.runCurrent()
        assertEquals(1, native.activeCollectors)

        collector.cancel()
        testScheduler.runCurrent()

        assertEquals(0, native.activeCollectors)
    }

    @Test
    fun addLocal_thenLocal_returnsTheSameTrack() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope)
        val track = FakeTrack("mic")

        val source = media.addLocal(track)

        assertSame(track, media.local(source))
    }

    @Test
    fun addLocal_twice_givesDistinctIds() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope)

        val first = media.addLocal(FakeTrack("mic"))
        val second = media.addLocal(FakeTrack("mic"))

        assertNotEquals(first, second)
    }

    @Test
    fun closeLocal_knownSource_closesTrackAndLocalBecomesNull() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope)
        val track = FakeTrack("mic")
        val source = media.addLocal(track)

        media.closeLocal(source)

        assertTrue(track.closed)
        assertNull(media.local(source))
    }

    @Test
    fun closeLocal_unknownSource_leavesOtherTracksOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope)
        val track = FakeTrack("mic")
        val source = media.addLocal(track)

        media.closeLocal(LocalSourceId(Uuid.random()))

        assertFalse(track.closed)
        assertSame(track, media.local(source))
    }

    @Test
    fun remoteAdded_thenRemoteTrack_returnsTheTrack() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope)
        val track = FakeTrack("mic")

        val stream = media.remoteAdded(track)

        assertSame(track, media.remoteTrack(stream))
    }

    @Test
    fun remoteEnded_thenRemoteTrack_isNullAndTrackStaysOpen() = runTest {
        val media = DefaultMedia(FakeMediaNative(), backgroundScope)
        val track = FakeTrack("mic")
        val stream: RemoteStreamId = media.remoteAdded(track)

        media.remoteEnded(stream)

        assertNull(media.remoteTrack(stream))
        assertFalse(track.closed)
    }

    @Test
    fun close_closesEveryLocalTrackAndTheNative() = runTest {
        val native = FakeMediaNative()
        val media = DefaultMedia(native, backgroundScope)
        val mic = FakeTrack("mic")
        val camera = FakeTrack("camera")
        media.addLocal(mic)
        media.addLocal(camera)

        media.close()

        assertTrue(mic.closed)
        assertTrue(camera.closed)
        assertTrue(native.closed)
    }
}
