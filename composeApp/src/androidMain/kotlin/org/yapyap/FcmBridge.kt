package org.yapyap

/**
 * FCM through Google Play services, which only `:androidApp`'s play flavor has; the foss flavor has none, so it never
 * reaches Firebase. The app is initialized at run time from a gateway's public identifiers, with no
 * `google-services.json` (docs/mobile/push-notifications.md, Spike Findings).
 */
interface FcmBridge {
    /** Whether Google Play services can deliver FCM on this device. */
    fun isAvailable(): Boolean

    /**
     * Initializes this process's default Firebase app for a gateway's project, from its four public identifiers (the
     * core's `FcmGatewayPublicConfig`, which `:androidApp` doesn't see). Once per process: Firebase can't take another
     * project in a process that has used one (P0), so a project switch waits for the next process start.
     */
    fun initialize(projectId: String, applicationId: String, apiKey: String, gcmSenderId: String)

    /** This device's token under the initialized project. */
    suspend fun token(): FcmToken

    /** Deletes the token, so that the project's gateway can no longer wake this device. */
    suspend fun deleteToken()
}
