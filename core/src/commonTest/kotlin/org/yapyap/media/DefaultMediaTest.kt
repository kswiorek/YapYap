package org.yapyap.media

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
