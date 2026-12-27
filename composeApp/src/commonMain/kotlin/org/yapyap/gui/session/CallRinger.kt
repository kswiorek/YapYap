package org.yapyap.gui.session

/** What a call ringing on this device sounds like. */
enum class RingSound {
    /** The ringtone, over and over. */
    RINGTONE,

    /** One short sound, for a call that comes during another. */
    CALL_WAITING,
}

/**
 * Plays the app's own ringing: on a desktop the bundled ringtone, on Android the phone's. [play] replaces what played
 * before and null stops it. It never blocks the caller and never throws, so a missing audio device stays silent.
 */
fun interface CallRinger {
    fun play(sound: RingSound?)

    object NoOp : CallRinger {
        override fun play(sound: RingSound?) = Unit
    }
}
