package org.yapyap

/**
 * The public identifiers of a Firebase project, in the shape `:androidApp`'s flavor bridges receive: it implements
 * [FcmBridge] without seeing `:core`, so the interface carries this plain Android-side value.
 */
data class FcmBridgeConfig(
    val projectId: String,
    val applicationId: String,
    val apiKey: String,
    val gcmSenderId: String,
)

/**
 * FCM through Google Play services, which only `:androidApp`'s play flavor has; the foss flavor has none, so it never
 * reaches Firebase. The app is initialized at run time from a gateway's public identifiers, with no
 * `google-services.json` (docs/modules/mobile/push-notifications.md, Spike Findings).
 */
interface FcmBridge {
    /** Whether Google Play services can deliver FCM on this device. */
    fun isAvailable(): Boolean

    /**
     * Initializes this process's default Firebase app for a gateway's project, from its four public identifiers.
     * Once per process: Firebase can't take another project in a process that has used one, so a project switch
     * waits for the next process start.
     */
    fun initialize(config: FcmBridgeConfig)

    /** This device's token under the initialized project. */
    suspend fun token(): FcmToken

    /** Deletes the token, so that the project's gateway can no longer wake this device. */
    suspend fun deleteToken()
}
