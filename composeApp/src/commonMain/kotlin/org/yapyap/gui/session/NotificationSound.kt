package org.yapyap.gui.session

/**
 * Plays the bundled notification sound. Callers ask for it only when the sound preference is on;
 * [play] never blocks the caller and never throws, so a missing audio device stays silent.
 */
fun interface NotificationSound {
    fun play()

    object NoOp : NotificationSound {
        override fun play() = Unit
    }
}
