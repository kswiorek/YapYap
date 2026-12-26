package org.yapyap.media

/**
 * The app's hold on where the system plays its call. While Telecom has a call of the app's, Telecom's own route wins over
 * any the app asks [android.media.AudioManager] for, so the choice has to reach the call there.
 */
public interface CallAudioRouter {
    /**
     * Plays the calls Telecom has, now and later, on [route], or where the system would for null. [address] tells one
     * Bluetooth device from another: its hardware address, which Android may hand out with all but the last two bytes
     * hidden, or its name. An output that is not there leaves the call where it is.
     */
    public fun play(route: AudioRoute?, address: String?)
}
