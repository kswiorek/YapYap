package org.yapyap.media

import WebRTC.RTCAudioSession
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalForeignApi::class)
class IosCallAudioTest {

    @Test
    fun soundStarts_sessionLockedByTheCaller_isRoutedOnceItIsFree() {
        val session = RTCAudioSession.sharedInstance()
        val waiting = mutableListOf<() -> Unit>()
        IosCallAudio(offCaller = { waiting += it }).use { audio ->
            // As libwebrtc calls it: a second lock on the same thread would abort the process.
            session.lockForConfiguration()
            audio.delegate.audioSessionDidStartPlayOrRecord(session)
            session.unlockForConfiguration()

            assertEquals(1, waiting.size)
            waiting.single()()
        }
    }
}
