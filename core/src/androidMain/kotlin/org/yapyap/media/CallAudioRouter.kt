package org.yapyap.media

/**
 * The app's hold on where the system plays its call. While Telecom has a call of the app's, Telecom's own route wins over
 * any the app asks [android.media.AudioManager] for, so the choice has to reach the call there.
 */
public interface CallAudioRouter {
    /**
     * Plays the calls Telecom has, now and later, on [output], or where the system would for null. An output that is not
     * there leaves the call where it is.
     */
    public fun play(output: CallOutput?)
}

/**
 * One of a phone's outputs for calls. [address] tells one headset from another, null for the built-in outputs: a
 * Bluetooth device's hardware address, which Android may hand out with all but the last two bytes hidden, or the
 * headset's name.
 */
public data class CallOutput(val route: AudioRoute, val address: String?) {
    /** The id it is listed and saved under, the same whenever it connects. */
    internal val id: MediaDeviceId
        get() = MediaDeviceId(listOfNotNull(PREFIX + route.name.lowercase(), address).joinToString(":"))

    internal companion object {
        private const val PREFIX = "speaker:"

        /** The output behind [id], connected or not; null for an id that is no output's. */
        fun of(id: MediaDeviceId): CallOutput? {
            if (!id.value.startsWith(PREFIX)) return null
            val parts = id.value.removePrefix(PREFIX).split(':', limit = 2)
            val route = AudioRoute.entries.firstOrNull { it.name.lowercase() == parts[0] } ?: return null
            return CallOutput(route, parts.getOrNull(1))
        }
    }
}
