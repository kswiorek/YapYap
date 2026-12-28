package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.VoicePrefs
import org.yapyap.gui.prefs.StreamAudio
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.OpenResult
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind

class CallControllerTextTest {
    private val shareQuality = VoicePrefs().streamQuality()

    private fun callTest(test: suspend CallFixture.() -> Unit) = runTest { CallFixture(this).test() }

    @Test
    fun mediaStalled_coreReportsStall_toastsOnce() = callTest {
        val media = RecordingMedia()
        val controller = newController(RecordingCallService(), media, newPrefs())
        startController(controller)
        assertTrue(errors.all.isEmpty())

        media.stalled.value = true
        runCurrent()

        errors.next()
        assertTrue(controller.mediaStalled.value)
        assertEquals(1, errors.all.size)
    }

    @Test
    fun start_microphoneLostInACall_saysSoOnce() = callTest {
        val service = RecordingCallService()
        startController(newController(service, RecordingMedia(), newPrefs()))
        service.current.value = call()
        runCurrent()
        assertTrue(errors.all.isEmpty())

        service.current.value = call(microphone = false)
        runCurrent()
        service.current.value = call(microphone = false, muted = true)
        runCurrent()

        errors.next()
        runCurrent()
        assertEquals(1, errors.all.size)
    }

    @Test
    fun start_joinedWithoutAMicrophone_isNoLoss() = callTest {
        val service = RecordingCallService()
        startController(newController(service, RecordingMedia(), newPrefs()))
        service.current.value = call()
        runCurrent()
        service.current.value = call(microphone = false)
        errors.next()
        // The text is loaded now, so from here on a loss is told within runCurrent: the last step shows it is.
        val other = call(microphone = false).copy(roomId = RoomId(Uuid.random()))

        service.current.value = other
        runCurrent()
        assertEquals(1, errors.all.size)

        service.current.value = other.copy(self = other.self.copy(microphone = true))
        runCurrent()
        service.current.value = other
        runCurrent()
        assertEquals(2, errors.all.size)
    }

    @Test
    fun toggleCamera_notAllowed_saysSoAndOpensNothing() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = phoneCameras()

        newController(service, media, newPrefs(), cameraAllowed = false).toggleCamera()
        runCurrent()

        errors.next()
        assertEquals(1, errors.all.size)
        assertTrue(media.openedDevices.isEmpty())
        assertTrue(service.publishes.isEmpty())
    }

    @Test
    fun join_microphoneRefused_toastsAndJoinsListeningOnly() = callTest {
        val service = RecordingCallService()
        val controller = newController(service, RecordingMedia(), newPrefs(), microphoneAllowed = false)

        controller.join(roomId)
        runCurrent()

        assertEquals(listOf(roomId), service.joins)
        errors.next()
        assertEquals(1, errors.all.size)
    }

    @Test
    fun shareScreen_desktopSoundFailed_keepsScreenAndReportsError() = callTest {
        val service = RecordingCallService()
        service.current.value = call()
        val media = RecordingMedia()
        val screen = LocalSourceId(Uuid.random())
        media.screenResult = OpenResult.Opened(screen)
        media.soundResult = OpenResult.Failed
        val prefs = newPrefs()
        updateVoice(prefs) { copy(streamAudio = StreamAudio.ALL_EXCEPT_YAPYAP) }
        newController(service, media, prefs).shareScreen(MediaDeviceId("screen-1"), shareQuality)
        runCurrent()

        assertEquals(listOf<Pair<SourceKind, LocalSourceId?>>(SourceKind.SCREEN to screen), service.publishes)
        assertEquals(emptyList(), media.closed)
        errors.next()
        assertEquals(1, errors.all.size)
    }
}
