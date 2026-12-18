package org.yapyap.media

/**
 * The reference-counted microphone and playout state of one [AndroidMediaNative]: call audio is in use while at least
 * one microphone track or playout is running. Opening the first one enters the call and returns true; closing the last
 * one leaves it and returns true, so the caller starts/stops mode, focus, proximity and routing on those edges only.
 */
internal class CallAudioTracker {
    private var microphones = 0
    private var playing = false
    private var active = false

    val isPlaying: Boolean get() = playing
    val inCall: Boolean get() = active

    fun openMicrophone(): Boolean {
        microphones += 1
        return beginIfNeeded()
    }

    fun closeMicrophone(): Boolean {
        if (microphones > 0) microphones -= 1
        return endIfNeeded()
    }

    fun startPlayout(): Boolean {
        playing = true
        return beginIfNeeded()
    }

    fun stopPlayout(): Boolean {
        playing = false
        return endIfNeeded()
    }

    /** Forgets every reference, e.g. when the media stack closes; returns whether a session was active. */
    fun reset(): Boolean {
        val was = active
        microphones = 0
        playing = false
        active = false
        return was
    }

    private fun beginIfNeeded(): Boolean {
        if (active || (microphones == 0 && !playing)) return false
        active = true
        return true
    }

    private fun endIfNeeded(): Boolean {
        if (!active || microphones > 0 || playing) return false
        active = false
        return true
    }
}
