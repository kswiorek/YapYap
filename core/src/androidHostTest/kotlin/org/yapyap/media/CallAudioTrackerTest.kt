package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallAudioTrackerTest {
    @Test
    fun microphoneAndPlayout_enterOnFirstAndLeaveOnLast() {
        val tracker = CallAudioTracker()

        assertTrue(tracker.openMicrophone())
        assertTrue(tracker.inCall)
        assertFalse(tracker.openMicrophone())
        assertFalse(tracker.startPlayout())
        assertFalse(tracker.startPlayout())
        assertTrue(tracker.isPlaying)
        assertFalse(tracker.closeMicrophone())
        assertFalse(tracker.stopPlayout())
        assertTrue(tracker.closeMicrophone())
        assertFalse(tracker.inCall)
    }

    @Test
    fun playoutOnly_entersOnStartAndLeavesOnStop() {
        val tracker = CallAudioTracker()

        assertTrue(tracker.startPlayout())
        assertTrue(tracker.inCall)
        assertTrue(tracker.stopPlayout())
        assertFalse(tracker.inCall)
    }

    @Test
    fun closingWithoutOpening_doesNotLeaveAStoppedSession() {
        val tracker = CallAudioTracker()

        assertFalse(tracker.closeMicrophone())
        assertFalse(tracker.stopPlayout())
        assertFalse(tracker.inCall)
    }

    @Test
    fun reset_reportsAnActiveSessionOnce() {
        val tracker = CallAudioTracker()
        tracker.openMicrophone()

        assertTrue(tracker.reset())
        assertFalse(tracker.inCall)
        assertFalse(tracker.reset())
    }
}
